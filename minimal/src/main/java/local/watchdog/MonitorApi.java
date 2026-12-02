package local.watchdog;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Value;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@RestController
class MonitorApi {
    private static final String API = "/hbgpc/apis";
    private static final String CAMERA = API + "/pm/SmartSite/v1/camera";
    private static final Logger LOG = LoggerFactory.getLogger(MonitorApi.class);
    private final MonitorDatabase database;
    private final EzvizLive ezviz;
    private final RecordingPlayback recording;
    private final Path mapKeyPath;

    MonitorApi(MonitorDatabase database, EzvizLive ezviz, RecordingPlayback recording,
               @Value("${monitor.tianditu-key-file:../private/tianditu.key}") String mapKeyFile) {
        this.database = database;
        this.ezviz = ezviz;
        this.recording = recording;
        this.mapKeyPath = Path.of(mapKeyFile);
    }

    @GetMapping("/hbgpc/map/settings")
    ResponseEntity<Map<String, String>> mapSettings() {
        String key = "";
        try {
            String value = Files.readString(mapKeyPath).strip();
            if (value.matches("[0-9a-fA-F]{32}")) {
                key = value;
            }
        } catch (IOException ignored) {
            // The overview stays on its schematic until a browser key is configured.
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("key", key));
    }

    @GetMapping("/health")
    ResponseEntity<Map<String, String>> health() throws SQLException {
        boolean ready = database.ready();
        return ResponseEntity.status(ready ? 200 : 503).body(Map.of("status", ready ? "UP" : "NOT_READY"));
    }

    @PostMapping(API + "/pm/v1/project/getProjectList")
    Result projects(@RequestBody ProjectQuery request) throws SQLException {
        return page(database.projects(clean(request.pName())), request.page(), request.size());
    }

    @PostMapping(CAMERA + "/getSmartSiteCameraList")
    Result cameras(@RequestBody CameraQuery request) throws SQLException {
        return page(database.cameras(clean(request.pId())), request.page(), request.size());
    }

    @PostMapping(CAMERA + "/getSmartSiteCameraPlayUrl")
    Result player(@RequestBody CameraQuery request) throws SQLException {
        String id = clean(request.sscId());
        if (database.camera(id, clean(request.pId())) == null) {
            return Result.failure(404, "此点位未配置可用的萤石视频");
        }
        String playerUrl = "/hbgpc/video/player.html?camera=" + URLEncoder.encode(id, StandardCharsets.UTF_8);
        return Result.ok(Map.of("playUrl", playerUrl));
    }

    @GetMapping("/hbgpc/player/stream")
    ResponseEntity<Result> stream(@RequestParam String camera) throws SQLException {
        MonitorDatabase.Camera configuration = database.camera(clean(camera), "");
        if (configuration == null) {
            return streamResponse(404, Result.failure(404, "此点位未配置可用的萤石视频"));
        }
        String compatibleUrl = "/hbgpc/player/compatible?camera="
                + URLEncoder.encode(configuration.id(), StandardCharsets.UTF_8);
        if (configuration.hasRecording()) {
            return streamResponse(200, Result.ok(Map.of("url", compatibleUrl, "mode", "recording")));
        }
        try {
            return streamResponse(200, Result.ok(Map.of("url", ezviz.address(configuration).toString(), "mode", "live", "compatibleUrl", compatibleUrl)));
        } catch (IOException error) {
            String message = error.getMessage();
            if (message == null || !message.startsWith("萤石接口")) {
                message = "无法获取萤石视频地址";
            }
            return streamResponse(502, Result.failure(502, message));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return streamResponse(503, Result.failure(503, "直播请求已中断"));
        }
    }

    @GetMapping("/hbgpc/player/compatible")
    ResponseEntity<StreamingResponseBody> compatible(@RequestParam String camera) throws SQLException {
        MonitorDatabase.Camera point = database.camera(clean(camera), "");
        if (point == null) {
            return ResponseEntity.notFound().build();
        }
        try {
            URI source = ezviz.address(point);
            StreamingResponseBody body = output -> recording.writeMp4(source, output);
            return ResponseEntity.ok().contentType(MediaType.parseMediaType("video/mp4"))
                    .cacheControl(CacheControl.noStore()).body(body);
        } catch (IOException error) {
            return ResponseEntity.status(502).build();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return ResponseEntity.status(503).build();
        }
    }

    @GetMapping({API + "/api/v1/SystemManage/GetConfigValuesByCodes",
                 API + "/api/v1/systemConfig/getSysConfigBaseByCodes"})
    Result configuration() {
        return Result.ok(List.of());
    }

    @PostMapping({API + "/jpbpm/v1/flow/getTemplatebyfileid",
                  API + "/api/v1/SystemManage/getDictionaryTreeByCodes"})
    Result optionalData() {
        return Result.ok(null);
    }

    @PostMapping(API + "/custom/v1/custom/selectList/8fe5acaada104e4a89d188220bd16d88")
    Result progressPhotos() {
        return Result.ok(List.of());
    }

    @PostMapping(CAMERA + "/getSmartSiteCameraStatuses")
    Result cameraStatuses(@RequestBody CameraQuery request) throws SQLException {
        return Result.ok(database.configuredCameras(clean(request.pId())).stream().map(ezviz::status).toList());
    }

    @PostMapping(CAMERA + "/getSmartSiteCameraCapabilities")
    ResponseEntity<Result> capabilities(@RequestBody(required = false) CameraQuery request) throws SQLException {
        String id = request == null ? "" : clean(request.sscId());
        String pId = request == null ? "" : clean(request.pId());
        MonitorDatabase.Camera camera = id.isEmpty() ? null : database.camera(id, pId);
        if (camera == null) {
            return streamResponse(200, Result.ok(Map.of(
                    "sscId", id,
                    "ptz", Map.of("vertical", false, "horizontal", false, "zoom", false),
                    "playback", false)));
        }
        try {
            EzvizLive.PtzCapabilities ptz = ezviz.capabilities(camera);
            return streamResponse(200, Result.ok(Map.of(
                    "sscId", camera.id(),
                    "ptz", Map.of("vertical", ptz.vertical(), "horizontal", ptz.horizontal(), "zoom", ptz.zoom()),
                    "playback", camera.hasRecording())));
        } catch (EzvizLive.PtzFailure failure) {
            return streamResponse(failure.code(), Result.failure(failure.code(), failure.getMessage()));
        }
    }

    @PostMapping(CAMERA + "/controlSmartSiteCameraPtz")
    ResponseEntity<Result> controlPtz(@RequestBody PtzQuery request) throws SQLException {
        String id = request == null ? "" : clean(request.sscId());
        MonitorDatabase.Camera camera = id.isEmpty() ? null : database.camera(id, "");
        if (camera == null || camera.hasRecording()) {
            return streamResponse(422, Result.failure(422, "该监控不支持云台"));
        }
        try {
            Map<String, Object> data = ezviz.controlPtz(
                    camera, clean(request.action()), clean(request.command()), request.speed(), clean(request.leaseId()));
            return streamResponse(200, Result.ok(data));
        } catch (EzvizLive.PtzFailure failure) {
            return streamResponse(
                    failure.code(),
                    new Result(false, failure.code(), failure.details(), 0, failure.getMessage()));
        }
    }

    @PostMapping({CAMERA + "/getSmartSiteCameraRecordCalendar",
                  CAMERA + "/getSmartSiteCameraRecordList",
                  CAMERA + "/getSmartSiteCameraPlaybackConfig"})
    ResponseEntity<Result> recordFallback() {
        return streamResponse(409, Result.failure(409, "免登录版请在左侧点位列表点击「视频4 · 回放测试」播放录像"));
    }

    @ExceptionHandler(SQLException.class)
    ResponseEntity<Result> databaseError(SQLException error) {
        LOG.error("Monitor database operation failed. SQL state: {}, vendor code: {}",
                error.getSQLState(), error.getErrorCode());
        return ResponseEntity.status(503).body(Result.failure(503, "无法读取本机监控数据库"));
    }

    private static Result page(List<?> rows, Integer page, Integer size) {
        int safeSize = size == null || size < 1 ? 20 : Math.min(size, 500);
        int safePage = page == null || page < 1 ? 1 : page;
        int start = (int) Math.min((safePage - 1L) * safeSize, rows.size());
        int end = Math.min(start + safeSize, rows.size());
        return new Result(true, 200, rows.subList(start, end), rows.size(), "");
    }

    private static String clean(String text) {
        return text == null ? "" : text.strip();
    }

    private static ResponseEntity<Result> streamResponse(int status, Result result) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(result);
    }

    record ProjectQuery(String pName, Integer page, Integer size) {}
    record CameraQuery(String pId, String sscId, Integer page, Integer size) {}
    record PtzQuery(String sscId, String action, String command, Integer speed, String leaseId) {}
    record Result(boolean success, int statusCode, Object data, int total, String message) {
        static Result ok(Object data) {
            return new Result(true, 200, data, 0, "");
        }

        static Result failure(int code, String message) {
            return new Result(false, code, null, 0, message);
        }
    }
}
