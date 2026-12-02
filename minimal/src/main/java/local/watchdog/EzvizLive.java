package local.watchdog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
class EzvizLive {
    private static final Logger LOG = LoggerFactory.getLogger(EzvizLive.class);
    private static final long PTZ_TTL_MS = 4_000L;
    private static final long PTZ_MAX_HOLD_MS = 60_000L;
    private static final Map<String, Integer> PTZ_DIRECTIONS = Map.of(
            "UP", 0,
            "DOWN", 1,
            "LEFT", 2,
            "RIGHT", 3,
            "ZOOM_IN", 8,
            "ZOOM_OUT", 9
    );

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper mapper;
    private final Map<String, CachedToken> tokens = new HashMap<>();
    private final Map<Device, DeviceStatus> devices = new ConcurrentHashMap<>();
    private final Map<String, PtzSlot> ptzSlots = new HashMap<>();
    private final ScheduledThreadPoolExecutor ptzTimers = new ScheduledThreadPoolExecutor(2, task -> {
        Thread thread = new Thread(task, "ezviz-ptz-watchdog");
        thread.setDaemon(true);
        return thread;
    });
    private volatile boolean closed;

    EzvizLive(ObjectMapper mapper) {
        this.mapper = mapper;
        this.ptzTimers.setRemoveOnCancelPolicy(true);
    }

    URI address(MonitorDatabase.Camera camera) throws IOException, InterruptedException {
        for (int attempt = 0; attempt < 2; attempt++) {
            String token = token(camera);
            Map<String, String> form = new HashMap<>(Map.of(
                    "accessToken", token, "deviceSerial", camera.serial(), "channelNo", camera.channel(),
                    "protocol", "2", "expireTime", "300", "quality", "1", "type", "1"));
            if (camera.hasRecording()) {
                setRecordingTime(form, camera.playbackUrl());
            }
            JsonNode response = callRaw("v2/live/address/get", form);
            String code = response.path("code").asText();
            if ("10002".equals(code) && attempt == 0) {
                invalidateToken(camera);
                continue;
            }
            if (!"200".equals(code)) {
                throw new IOException(code.matches("[0-9]{1,8}") ? "萤石接口返回 " + code : "萤石接口请求失败");
            }
            String url = response.path("data").path("url").asText();
            URI uri;
            try {
                uri = URI.create(url);
            } catch (IllegalArgumentException error) {
                throw new IOException("Unexpected live address");
            }
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo() != null
                    || !"open.ys7.com".equalsIgnoreCase(uri.getHost()) || url.contains(token)) {
                throw new IOException("Unexpected live address");
            }
            return uri;
        }
        throw new IOException("萤石凭证已失效，请重试");
    }

    private static final Pattern TIME_RANGE = Pattern.compile("[?&]begin=([0-9]{14})&end=([0-9]{14})(?:&|$)");
    private static final DateTimeFormatter LINK_TIME = DateTimeFormatter.ofPattern("uuuuMMddHHmmss")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter API_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss");

    private static void setRecordingTime(Map<String, String> form, String playbackUrl) throws IOException {
        var range = TIME_RANGE.matcher(playbackUrl);
        if (!range.find()) {
            throw new IOException("萤石接口回放时间配置无效");
        }
        try {
            var begin = LocalDateTime.parse(range.group(1), LINK_TIME);
            var end = LocalDateTime.parse(range.group(2), LINK_TIME);
            if (!end.isAfter(begin)) {
                throw new IOException("萤石接口回放时间配置无效");
            }
            form.put("type", "2");
            form.put("startTime", API_TIME.format(begin));
            form.put("endTime", API_TIME.format(end));
        } catch (DateTimeParseException error) {
            throw new IOException("萤石接口回放时间配置无效");
        }
    }

    CameraStatus status(MonitorDatabase.Camera camera) {
        if (camera.hasRecording()) {
            return new CameraStatus(camera.id(), "unknown", null);
        }
        Device key = new Device(camera.serial(), camera.appKey(), camera.appSecret());
        DeviceStatus snapshot = devices.compute(key, (device, existing) ->
                existing != null && existing.expiresAt() > System.currentTimeMillis()
                        ? existing : fetchStatus(camera));
        return new CameraStatus(camera.id(), snapshot.channels().getOrDefault(camera.channel(), "unknown"),
                snapshot.checkedAt());
    }

    PtzCapabilities capabilities(MonitorDatabase.Camera camera) {
        if (camera == null || camera.hasRecording()) {
            return PtzCapabilities.NONE;
        }
        String[] binding = ptzBinding(camera);
        PtzSlot slot = ptzSlot(binding);
        synchronized (slot) {
            return fetchCapabilities(slot, camera, binding);
        }
    }

    Map<String, Object> controlPtz(MonitorDatabase.Camera camera, String action, String command,
                                   Integer speed, String leaseId) {
        if (closed) {
            throw new PtzFailure(503, "云台服务正在关闭", null);
        }
        String normalizedAction = action == null ? "" : action.trim().toUpperCase(Locale.ROOT);
        if (!List.of("START", "RENEW", "STOP").contains(normalizedAction)) {
            throw new PtzFailure(400, "云台动作必须为 START、RENEW 或 STOP", null);
        }
        String normalizedCommand = command == null ? "" : command.trim().toUpperCase(Locale.ROOT);
        int normalizedSpeed = speed == null ? 1 : speed;
        if ("START".equals(normalizedAction)) {
            if (!PTZ_DIRECTIONS.containsKey(normalizedCommand)) {
                throw new PtzFailure(400, "云台命令仅支持上下左右与变倍", null);
            }
            if (normalizedSpeed < 1 || normalizedSpeed > 2) {
                normalizedSpeed = normalizedSpeed < 1 ? 1 : 2;
            }
        }
        String[] binding = ptzBinding(camera);
        PtzSlot slot = ptzSlot(binding);
        synchronized (slot) {
            if (closed) {
                throw new PtzFailure(503, "云台服务正在关闭", null);
            }
            PtzLease current = slot.lease;
            if ("START".equals(normalizedAction)) {
                if (current != null) {
                    throw new PtzFailure(409, "该通道已有云台操作，请等待停止后再试", null);
                }
                PtzCapabilities caps = fetchCapabilities(slot, camera, binding);
                boolean supported = normalizedCommand.startsWith("ZOOM")
                        ? caps.zoom()
                        : ("UP".equals(normalizedCommand) || "DOWN".equals(normalizedCommand))
                        ? caps.vertical()
                        : caps.horizontal();
                if (!supported) {
                    throw new PtzFailure(422, "该通道不支持此云台动作", null);
                }
                long now = System.nanoTime();
                PtzLease lease = new PtzLease(camera, binding, normalizedCommand, PTZ_DIRECTIONS.get(normalizedCommand), now);
                slot.lease = lease;
                try {
                    callPtzVendor("ptz/start", camera, binding, lease.direction, normalizedSpeed);
                } catch (PtzFailure failure) {
                    if (failure.uncertain()) {
                        stopLease(slot, lease, "START_UNCERTAIN");
                    } else {
                        slot.lease = null;
                    }
                    Map<String, Object> details = slot.lease != null ? leaseView(lease, "STOP_UNCERTAIN") : null;
                    throw new PtzFailure(failure.code(), failure.getMessage(), details);
                }
                lease.deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PTZ_TTL_MS);
                scheduleWatchdog(slot, lease);
                LOG.info("PTZ START accepted: camera={} command={}", camera.id(), normalizedCommand);
                return leaseView(lease, "COMMAND_ACCEPTED");
            }

            if ("STOP".equals(normalizedAction)) {
                if (current == null) {
                    Map<String, Object> done = new LinkedHashMap<>();
                    done.put("status", "STOP_ACCEPTED");
                    done.put("leaseId", leaseId == null ? "" : leaseId);
                    done.put("renewAfterMs", 1000);
                    done.put("remainingMs", 0L);
                    return done;
                }
                if (leaseId == null || leaseId.isEmpty()) {
                    throw new PtzFailure(409, "缺少云台控制租约，请重新操作", null);
                }
                if (!current.id.equals(leaseId)) {
                    Map<String, Object> done = new LinkedHashMap<>();
                    done.put("status", "STOP_ACCEPTED");
                    done.put("leaseId", leaseId);
                    done.put("renewAfterMs", 1000);
                    done.put("remainingMs", 0L);
                    return done;
                }
                if (!stopLease(slot, current, "EXPLICIT")) {
                    throw new PtzFailure(502, "停止请求未确认，请重试停止", leaseView(current, "STOP_UNCERTAIN"));
                }
                LOG.info("PTZ STOP accepted: camera={} command={}", camera.id(), current.command);
                return leaseView(current, "STOP_ACCEPTED");
            }

            // RENEW
            if (current == null || leaseId == null || !current.id.equals(leaseId)) {
                throw new PtzFailure(409, "控制租约已结束，请重新按住按钮", null);
            }
            long now = System.nanoTime();
            if (current.quarantined || now >= current.deadline) {
                if (!current.quarantined) {
                    stopLease(slot, current, "EXPIRED");
                }
                throw new PtzFailure(409, "控制租约已到期，请重新按住按钮", null);
            }
            current.deadline = Math.min(now + TimeUnit.MILLISECONDS.toNanos(PTZ_TTL_MS), current.hardDeadline);
            scheduleWatchdog(slot, current);
            return leaseView(current, "LEASE_RENEWED");
        }
    }

    private String[] ptzBinding(MonitorDatabase.Camera camera) {
        String serial = camera.serial() == null ? "" : camera.serial().trim().toUpperCase(Locale.ROOT);
        String channelText = camera.channel() == null || camera.channel().isBlank() ? "1" : camera.channel().trim();
        try {
            int channel = Integer.parseInt(channelText);
            if (serial.isEmpty() || channel < 1 || channel > 65535) {
                throw new IllegalArgumentException();
            }
            return new String[]{serial, Integer.toString(channel)};
        } catch (IllegalArgumentException error) {
            throw new PtzFailure(422, "萤石设备序列号或通道号配置不正确", null);
        }
    }

    private synchronized PtzSlot ptzSlot(String[] binding) {
        if (closed) {
            throw new PtzFailure(503, "云台服务正在关闭", null);
        }
        String key = binding[0] + ":" + binding[1];
        PtzSlot slot = ptzSlots.get(key);
        if (slot == null) {
            if (ptzSlots.size() >= 256) {
                throw new PtzFailure(503, "云台通道数量已达上限", null);
            }
            slot = new PtzSlot();
            ptzSlots.put(key, slot);
        }
        return slot;
    }

    private PtzCapabilities fetchCapabilities(PtzSlot slot, MonitorDatabase.Camera camera, String[] binding) {
        long now = System.nanoTime();
        if (slot.capabilities != null && now < slot.capabilityDeadline) {
            return slot.capabilities;
        }
        JsonNode data = callPtzVendor("capacity", camera, binding, null, null).path("data");
        if (!data.isObject()) {
            throw new PtzFailure(502, "萤石云台能力查询失败", null);
        }
        boolean fallback = "1".equals(data.path("support_ptz").asText());
        boolean vertical = data.has("ptz_top_bottom") ? "1".equals(data.path("ptz_top_bottom").asText()) : fallback;
        boolean horizontal = data.has("ptz_left_right") ? "1".equals(data.path("ptz_left_right").asText()) : fallback;
        boolean zoom = data.has("ptz_zoom") ? "1".equals(data.path("ptz_zoom").asText()) : fallback;
        PtzCapabilities capabilities = new PtzCapabilities(vertical, horizontal, zoom);
        slot.capabilities = capabilities;
        slot.capabilityDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        return capabilities;
    }

    private JsonNode callPtzVendor(String operation, MonitorDatabase.Camera camera, String[] binding,
                                   Integer direction, Integer speed) {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                Map<String, String> form = new LinkedHashMap<>();
                form.put("accessToken", ptzToken(camera));
                form.put("deviceSerial", binding[0]);
                form.put("channelNo", binding[1]);
                if (direction != null) {
                    form.put("direction", direction.toString());
                }
                if (speed != null) {
                    form.put("speed", speed.toString());
                }
                JsonNode response = callRaw("device/" + operation, form, Duration.ofSeconds(5));
                String code = response.path("code").asText();
                if ("200".equals(code)) {
                    return response;
                }
                if ("10002".equals(code)) {
                    if (attempt == 0) {
                        invalidateToken(camera);
                        continue;
                    }
                    throw new PtzFailure(502, "萤石凭证已失效，请重试", null);
                }
                if ("60000".equals(code) || "60020".equals(code)) {
                    throw new PtzFailure(422, "设备不支持此云台操作", null);
                }
                if ("60001".equals(code)) {
                    throw new PtzFailure(403, "萤石账号没有该通道的云台权限", null);
                }
                if ("20007".equals(code)) {
                    throw new PtzFailure(409, "摄像头当前离线", null);
                }
                if (List.of("60002", "60003", "60004", "60005").contains(code)) {
                    throw new PtzFailure(409, "云台已到达限位", null);
                }
                if (List.of("20001", "20002", "20014", "20032").contains(code)) {
                    throw new PtzFailure(422, "萤石设备或通道配置无效（返回码 " + code + "）", null);
                }
                if ("20018".equals(code)) {
                    throw new PtzFailure(403, "萤石账号未获此设备的控制权限（返回码 " + code + "）", null);
                }
                if ("10001".equals(code)) {
                    throw new PtzFailure(400, "萤石拒绝了云台请求参数（返回码 " + code + "）", null);
                }
                String vendorCode = code.matches("[0-9]{1,8}") ? code : "未知";
                throw new PtzFailure(502, "萤石云台请求未成功（返回码 " + vendorCode + "）", null, true);
            } catch (PtzFailure failure) {
                throw failure;
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new PtzFailure(503, "云台请求已中断", null, true);
            } catch (IOException error) {
                throw new PtzFailure(502, "萤石云台请求超时或网络异常", null, true);
            }
        }
        throw new PtzFailure(502, "萤石凭证已失效，请重试", null);
    }

    private String ptzToken(MonitorDatabase.Camera camera) {
        try {
            return token(camera);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new PtzFailure(503, "获取萤石云台凭证时请求中断", null);
        } catch (IOException error) {
            throw new PtzFailure(502, "获取萤石云台凭证失败", null);
        }
    }

    private void scheduleWatchdog(PtzSlot slot, PtzLease lease) {
        if (lease.timer != null) {
            lease.timer.cancel(false);
        }
        long delayNanos = Math.max(1L, lease.deadline - System.nanoTime());
        lease.timer = ptzTimers.schedule(() -> {
            synchronized (slot) {
                if (slot.lease == lease && !lease.quarantined) {
                    if (System.nanoTime() >= lease.deadline) {
                        stopLease(slot, lease, "WATCHDOG");
                    } else {
                        scheduleWatchdog(slot, lease);
                    }
                }
            }
        }, delayNanos, TimeUnit.NANOSECONDS);
    }

    private boolean stopLease(PtzSlot slot, PtzLease lease, String reason) {
        if (slot.lease != lease) {
            return true;
        }
        boolean accepted = false;
        for (int attempt = 0; attempt < 3 && !accepted; attempt++) {
            try {
                callPtzVendor("ptz/stop", lease.camera, lease.binding, lease.direction, null);
                accepted = true;
            } catch (RuntimeException ignored) {
                // Retry stop to avoid runaway PTZ movement
            }
        }
        if (lease.timer != null) {
            lease.timer.cancel(false);
        }
        if (accepted) {
            slot.lease = null;
        } else {
            lease.quarantined = true;
        }
        LOG.info("PTZ STOP ({}): camera={} accepted={}", reason, lease.camera.id(), accepted);
        return accepted;
    }

    private static Map<String, Object> leaseView(PtzLease lease, String status) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", status);
        result.put("leaseId", lease.id);
        result.put("renewAfterMs", 1000);
        result.put("remainingMs", Math.max(0L, TimeUnit.NANOSECONDS.toMillis(lease.deadline - System.nanoTime())));
        return result;
    }

    @PreDestroy
    void close() {
        closed = true;
        List<PtzSlot> all;
        synchronized (this) {
            all = new ArrayList<>(ptzSlots.values());
        }
        for (PtzSlot slot : all) {
            synchronized (slot) {
                if (slot.lease != null) {
                    stopLease(slot, slot.lease, "SHUTDOWN");
                }
            }
        }
        ptzTimers.shutdownNow();
    }

    private DeviceStatus fetchStatus(MonitorDatabase.Camera camera) {
        try {
            JsonNode data = call("device/camera/list", Map.of(
                    "accessToken", token(camera), "deviceSerial", camera.serial()));
            Map<String, String> channels = new HashMap<>();
            if (data.isArray()) {
                for (JsonNode channel : data) {
                    if (!camera.serial().equalsIgnoreCase(channel.path("deviceSerial").asText())) {
                        continue;
                    }
                    String state = switch (channel.path("status").asText()) {
                        case "1" -> "online";
                        case "0" -> "offline";
                        default -> "unknown";
                    };
                    channels.put(channel.path("channelNo").asText(), state);
                }
            }
            long now = System.currentTimeMillis();
            return new DeviceStatus(channels, now, now + 30_000);
        } catch (IOException error) {
            return new DeviceStatus(Map.of(), null, System.currentTimeMillis() + 5000);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return new DeviceStatus(Map.of(), null, System.currentTimeMillis() + 5000);
        }
    }

    private synchronized String token(MonitorDatabase.Camera camera) throws IOException, InterruptedException {
        CachedToken current = tokens.get(camera.appKey());
        if (current != null && current.expiresAt() > System.currentTimeMillis() + 60_000) {
            return current.value();
        }
        JsonNode data = call("token/get", Map.of("appKey", camera.appKey(), "appSecret", camera.appSecret()));
        String value = data.path("accessToken").asText();
        if (value.isBlank()) {
            throw new IOException("EZVIZ token unavailable");
        }
        tokens.put(camera.appKey(), new CachedToken(value, data.path("expireTime").asLong()));
        return value;
    }

    private synchronized void invalidateToken(MonitorDatabase.Camera camera) {
        tokens.remove(camera.appKey());
    }

    private JsonNode call(String endpoint, Map<String, String> form) throws IOException, InterruptedException {
        JsonNode json = callRaw(endpoint, form);
        if (!"200".equals(json.path("code").asText())) {
            String code = json.path("code").asText();
            throw new IOException(code.matches("[0-9]{1,8}") ? "萤石接口返回 " + code : "萤石接口请求失败");
        }
        return json.path("data");
    }

    private JsonNode callRaw(String endpoint, Map<String, String> form) throws IOException, InterruptedException {
        return callRaw(endpoint, form, Duration.ofSeconds(12));
    }

    private JsonNode callRaw(String endpoint, Map<String, String> form, Duration timeout)
            throws IOException, InterruptedException {
        String body = form.entrySet().stream()
                .map(entry -> encode(entry.getKey()) + "=" + encode(entry.getValue()))
                .collect(Collectors.joining("&"));
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://open.ys7.com/api/lapp/" + endpoint))
                .timeout(timeout)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        JsonNode json = mapper.readTree(response.body());
        if (response.statusCode() != 200 || json == null) {
            throw new IOException("萤石接口请求失败");
        }
        return json;
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    record CameraStatus(String sscId, String onlineStatus, Long checkedAt) {}
    record PtzCapabilities(boolean vertical, boolean horizontal, boolean zoom) {
        static final PtzCapabilities NONE = new PtzCapabilities(false, false, false);
    }

    static final class PtzFailure extends RuntimeException {
        private final int code;
        private final Map<String, Object> details;

        private final boolean uncertain;

        PtzFailure(int code, String message, Map<String, Object> details) {
            this(code, message, details, false);
        }

        PtzFailure(int code, String message, Map<String, Object> details, boolean uncertain) {
            super(message);
            this.uncertain = uncertain;
            this.code = code;
            this.details = details;
        }

        boolean uncertain() {
            return uncertain;
        }

        int code() {
            return code;
        }

        Map<String, Object> details() {
            return details;
        }
    }

    private static final class PtzSlot {
        PtzLease lease;
        PtzCapabilities capabilities;
        long capabilityDeadline;
    }

    private static final class PtzLease {
        final String id = UUID.randomUUID().toString();
        final MonitorDatabase.Camera camera;
        final String[] binding;
        final String command;
        final int direction;
        final long hardDeadline;
        long deadline;
        boolean quarantined;
        ScheduledFuture<?> timer;

        PtzLease(MonitorDatabase.Camera camera, String[] binding, String command, int direction, long now) {
            this.camera = camera;
            this.binding = binding;
            this.command = command;
            this.direction = direction;
            this.hardDeadline = now + TimeUnit.MILLISECONDS.toNanos(PTZ_MAX_HOLD_MS);
            this.deadline = now + TimeUnit.MILLISECONDS.toNanos(PTZ_TTL_MS);
        }
    }

    private record Device(String serial, String appKey, String appSecret) {
        @Override
        public String toString() {
            return "Device[configuration redacted]";
        }
    }
    private record DeviceStatus(Map<String, String> channels, Long checkedAt, long expiresAt) {}
    private record CachedToken(String value, long expiresAt) {}
}
