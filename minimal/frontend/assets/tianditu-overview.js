import './vendor/leaflet.js';

const L = globalThis.L;
const KEY_STORAGE = 'monitoring:tianditu-browser-key';
const KEY_PATTERN = /^[0-9a-f]{32}$/i;
const WUHAN = [30.56, 114.32];
const TILE_OPTIONS = {
    subdomains: '01234567',
    minZoom: 4,
    maxZoom: 18,
    keepBuffer: 1,
    referrerPolicy: 'strict-origin-when-cross-origin'
};

function tileUrl(layer, key) {
    return 'https://t{s}.tianditu.gov.cn/' + layer + '_w/wmts'
        + '?SERVICE=WMTS&REQUEST=GetTile&VERSION=1.0.0&LAYER=' + layer
        + '&STYLE=default&TILEMATRIXSET=w&FORMAT=tiles&TILEMATRIX={z}&TILEROW={y}&TILECOL={x}&tk='
        + encodeURIComponent(key);
}

function localKey() {
    try {
        return localStorage.getItem(KEY_STORAGE) || '';
    } catch {
        return '';
    }
}

function saveKey(key) {
    try {
        if (key) localStorage.setItem(KEY_STORAGE, key);
        else localStorage.removeItem(KEY_STORAGE);
    } catch {
        // The active map can still use the key for this tab.
    }
}

export function createTianDiTuOverview(element, { onSelect, onEnter, onState, initialKey }) {
    let visible = false;
    let disposed = false;
    let key = '';
    let keyInitialized = false;
    let pending = null;
    let points = [];
    let selectedId;
    let map;
    let base;
    let labels;
    let timer;
    let viewIds = '';
    const markers = new Map();
    const notice = document.createElement('p');
    notice.className = 'tdt-map-message';
    notice.setAttribute('role', 'status');
    notice.hidden = true;
    element.append(notice);

    const dialog = document.createElement('dialog');
    dialog.className = 'tdt-settings-dialog';
    dialog.setAttribute('aria-labelledby', 'tdt-settings-title');
    dialog.innerHTML = `<form>
        <h2 id="tdt-settings-title">天地图设置</h2>
        <label for="tdt-browser-key">浏览器端 Key</label>
        <input id="tdt-browser-key" type="password" autocomplete="off" spellcheck="false" required>
        <p class="tdt-settings-help">密钥保存在当前浏览器。控制台如设置了域名白名单，请允许当前监控页面的地址。</p>
        <p class="tdt-settings-feedback" role="status" aria-live="polite"></p>
        <div class="tdt-settings-actions">
            <button type="button" data-action="clear">恢复本机配置</button>
            <button type="button" data-action="cancel">取消</button>
            <button type="submit">连接天地图</button>
        </div>
    </form>`;
    document.body.append(dialog);
    const form = dialog.querySelector('form');
    const input = dialog.querySelector('input');
    const feedback = dialog.querySelector('[role="status"]');
    const submit = dialog.querySelector('[type="submit"]');

    function report(state, message = '') {
        element.dataset.mapState = state;
        element.setAttribute('aria-hidden', String(state !== 'ready'));
        onState(state);
        notice.textContent = message;
        notice.hidden = state !== 'loading' && state !== 'error';
        feedback.textContent = message;
        submit.disabled = state === 'loading';
    }

    function dropLayers() {
        clearTimeout(timer);
        pending = null;
        base?.off().remove();
        labels?.off().remove();
        base = labels = undefined;
    }

    function ensureMap() {
        if (map) return;
        map = L.map(element, { zoomControl: true, minZoom: 4, maxZoom: 18, scrollWheelZoom: false });
        map.setView(WUHAN, 11);
        map.attributionControl.setPrefix(false);
        L.control.scale({ imperial: false }).addTo(map);
        updateMarkers();
    }

    function connect(candidate, save) {
        dropLayers();
        if (!visible || !candidate) return;
        ensureMap();
        map.invalidateSize({ pan: false });
        const layers = { candidate, save, vec: false, cva: false };
        pending = layers;
        report('loading', '正在连接天地图…');

        function complete() {
            if (pending !== layers || !layers.vec || !layers.cva) return;
            clearTimeout(timer);
            pending = null;
            key = candidate;
            if (save) saveKey(key);
            report('ready');
            if (dialog.open) dialog.close();
        }

        function failed() {
            if (pending !== layers) return;
            dropLayers();
            report('error', '天地图瓦片加载失败，请检查 Key、域名白名单和网络。');
        }

        function makeLayer(type) {
            return L.tileLayer(tileUrl(type, candidate), {
                ...TILE_OPTIONS,
                attribution: type === 'vec' ? '<a href="https://www.tianditu.gov.cn/" target="_blank" rel="noopener noreferrer">天地图</a>' : '',
                zIndex: type === 'vec' ? 1 : 2
            }).on('tileload', () => {
                layers[type] = true;
                complete();
            }).on('load', () => {
                if (!layers[type]) failed();
            });
        }

        base = makeLayer('vec');
        labels = makeLayer('cva');
        timer = setTimeout(failed, 12000);
        base.addTo(map);
        if (pending === layers) labels.addTo(map);
    }

    function buildMarker(point) {
        const id = point.project.id;
        const button = document.createElement('button');
        button.type = 'button';
        const dot = document.createElement('span');
        dot.className = 'tdt-project-dot';
        const title = document.createElement('span');
        title.className = 'tdt-project-name';
        button.append(dot, title);
        L.DomEvent.disableClickPropagation(button);
        button.addEventListener('click', () => onSelect(id));
        button.addEventListener('dblclick', () => onEnter(id));
        const icon = L.divIcon({ html: button, className: 'tdt-project-pin', iconSize: [1, 1], iconAnchor: [0, 0] });
        const marker = L.marker([point.project.lat, point.project.lng], { icon, keyboard: false, interactive: false }).addTo(map);
        return { marker, button, title };
    }

    function updateMarkers() {
        if (!map) return;
        const ids = new Set(points.map(point => point.project.id));
        for (const [id, record] of markers) {
            if (!ids.has(id)) {
                record.marker.remove();
                markers.delete(id);
            }
        }
        for (const point of points) {
            const { id, name, lat, lng } = point.project;
            const record = markers.get(id) || buildMarker(point);
            markers.set(id, record);
            record.marker.setLatLng([lat, lng]);
            record.marker.setZIndexOffset(id === selectedId ? 1000 : 0);
            record.button.className = 'tdt-project-button ' + point.status;
            record.button.setAttribute('aria-pressed', String(id === selectedId));
            record.button.title = name + '（' + point.stats.total + '路）';
            record.title.textContent = name;
        }

        const signature = points.map(point => point.project.id + ':' + point.project.lat + ':' + point.project.lng).join('|');
        if (signature && signature !== viewIds) {
            viewIds = signature;
            map.fitBounds(points.map(point => [point.project.lat, point.project.lng]), {
                padding: [42, 42], maxZoom: 13, animate: false
            });
        }
    }

    form.addEventListener('submit', event => {
        event.preventDefault();
        const candidate = input.value.trim();
        if (!KEY_PATTERN.test(candidate)) {
            feedback.textContent = '请输入天地图控制台提供的 32 位浏览器端 Key。';
            return;
        }
        connect(candidate, true);
    });
    dialog.querySelector('[data-action="cancel"]').addEventListener('click', () => dialog.close());
    dialog.querySelector('[data-action="clear"]').addEventListener('click', async () => {
        saveKey('');
        const configured = await initialKey().catch(() => '');
        key = KEY_PATTERN.test(configured || '') ? configured : '';
        if (disposed) return;
        if (key) {
            connect(key, false);
        } else {
            dropLayers();
            report('idle', '未配置天地图 Key，正在显示项目示意图。');
            dialog.close();
        }
    });
    dialog.addEventListener('close', () => {
        if (pending?.save) {
            dropLayers();
            if (key) connect(key, false);
            else report('idle', '未配置天地图 Key，正在显示项目示意图。');
        }
        input.value = '';
    });

    return {
        update(nextPoints, nextSelected) {
            if (map && nextSelected !== selectedId) {
                const point = nextPoints.find(item => item.project.id === nextSelected)?.project;
                if (point && !map.getBounds().pad(-0.1).contains([point.lat, point.lng])) {
                    map.panTo([point.lat, point.lng], { animate: false });
                }
            }
            points = nextPoints;
            selectedId = nextSelected;
            updateMarkers();
        },
        async setVisible(nextVisible) {
            visible = nextVisible;
            if (!visible || disposed) return;
            if (!keyInitialized) {
                keyInitialized = true;
                const saved = localKey();
                try {
                    const configured = saved || await initialKey();
                    if (KEY_PATTERN.test(configured || '')) key = configured;
                } catch {}
                if (disposed || !visible) return;
                if (key) connect(key, false);
                else report('idle', '未配置天地图 Key，正在显示项目示意图。');
            }
            if (!pending && !base && key && element.dataset.mapState !== 'error') connect(key, false);
            if (map) requestAnimationFrame(() => visible && map?.invalidateSize({ pan: false }));
        },
        settings() {
            input.value = key;
            dialog.showModal();
            input.focus();
        },
        destroy() {
            disposed = true;
            dropLayers();
            map?.remove();
            map = undefined;
            dialog.remove();
        }
    };
}
