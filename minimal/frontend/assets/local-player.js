const video = document.querySelector('video');
const status = document.querySelector('#status');
const camera = new URLSearchParams(location.search).get('camera');
let player;
let renewal;
let connectionTimeout;
let stopped = false;
let retries = 0;
let recording = false;
let compatibleUrl;
let usingCompatible = false;

function show(message) {
    status.textContent = message;
    status.hidden = false;
}

function retry() {
    clearTimeout(connectionTimeout);
    clearTimeout(renewal);
    if (stopped) return;
    if (retries >= 2) {
        show('视频连接失败，请重新选择点位');
        return;
    }
    retries += 1;
    renewal = setTimeout(start, 1500 * retries);
}

async function start() {
    if (stopped) return;
    clearTimeout(renewal);
    renewal = undefined;
    clearTimeout(connectionTimeout);
    player?.destroy();
    player = undefined;
    show('正在连接视频');
    try {
        const query = new URLSearchParams({ camera: camera ?? '' });
        const response = await fetch('/hbgpc/player/stream?' + query, { cache: 'no-store' });
        const result = await response.json();
        if (!response.ok) {
            show(result.message || '获取视频地址失败');
            return;
        }
        if (stopped) return;
        recording = result.data.mode === 'recording';
        compatibleUrl = result.data.compatibleUrl;
        usingCompatible = recording;
        video.controls = recording;
        video.setAttribute('aria-label', recording ? '录像回放' : '实时监控');
        if (recording || video.canPlayType('application/vnd.apple.mpegurl')) {
            video.src = result.data.url;
        } else if (window.Hls?.isSupported()) {
            player = new Hls({ maxBufferLength: 12, backBufferLength: 12 });
            player.on(Hls.Events.ERROR, (_event, data) => {
                if (data.fatal && !usingCompatible && !useCompatibleLive()) retry();
            });
            player.loadSource(result.data.url);
            player.attachMedia(video);
        } else {
            show('此浏览器不支持直播，请使用 Chrome 或 Edge');
            return;
        }
        connectionTimeout = setTimeout(retry, 20000);
    } catch {
        retry();
    }
}

function useCompatibleLive() {
    if (stopped || recording || usingCompatible || !compatibleUrl) return false;
    usingCompatible = true;
    clearTimeout(connectionTimeout);
    clearTimeout(renewal);
    renewal = undefined;
    player?.destroy();
    player = undefined;
    show('正在以兼容模式连接直播');
    video.src = compatibleUrl;
    connectionTimeout = setTimeout(retry, 25000);
    return true;
}

function markReady() {
    if (video.error || !video.videoWidth || video.readyState < HTMLMediaElement.HAVE_CURRENT_DATA) return;
    clearTimeout(connectionTimeout);
    status.hidden = true;
    retries = 0;
    if (!recording && !renewal) renewal = setTimeout(start, 280000);
}
video.addEventListener('error', () => {
    if (useCompatibleLive()) return;
    clearTimeout(connectionTimeout);
    show(recording ? '录像暂时无法播放，请重新选择回放点位' : '直播画面加载失败，请重新选择点位');
});
video.addEventListener('loadeddata', markReady);
video.addEventListener('playing', markReady);
video.addEventListener('timeupdate', markReady);
window.addEventListener('pagehide', () => {
    stopped = true;
    clearTimeout(connectionTimeout);
    clearTimeout(renewal);
    player?.destroy();
});
start();