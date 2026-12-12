/* Script products are fetched only after the job has completed. */
function clearImageSizeWhenLoaded(img) {
    img.removeAttribute('width');
    img.removeAttribute('height');
}
async function startScriptPage() {
    const img = document.getElementById('outputImage'), status = document.getElementById('jobStatus');
    const bar = document.getElementById('jobProgress'), consoleFrame = document.getElementById('stdoutp');
    const url = new URL(img.dataset.src, location.href), progress = new URL(url);
    progress.searchParams.delete('img');
    progress.searchParams.set('progress', '1');
    // A forced run should not be repeated by an ordinary reload.
    const page = new URL(location.href);
    if (page.searchParams.has('recalculate')) {
        page.searchParams.delete('recalculate');
        history.replaceState(null, '', page);
    }
    const consoleURL = new URL(progress);
    consoleURL.searchParams.delete('progress');
    consoleURL.searchParams.set('liveConsole', '1');
    const live = document.getElementById('liveConsole');
    const placeholder = document.getElementById('plotPlaceholder');
    const message = document.getElementById('placeholderMessage');
    const detail = document.getElementById('placeholderDetail');
    const overlay = document.getElementById('scriptOverlay');
    // Keep one completed image per browser tab, across parameter submissions.
    // Store bytes rather than a server URL, which may expire or trigger a job.
    const previousKey = 'autoplot.previousPlot.v1:' + location.pathname;
    const scriptAddress = document.getElementById('scriptAddress').value;
    const frame = document.getElementById('plotFrame');
    const previous = document.createElement('img');
    previous.id = 'previousPlot';
    previous.alt = 'Previous result for this script';
    previous.hidden = true;
    frame.insertBefore(previous, placeholder);
    let finished = false;
    try {
        const saved = JSON.parse(sessionStorage.getItem(previousKey) || 'null');
        if (saved && saved.script === scriptAddress &&
                saved.image.startsWith('data:image/png;base64,')) {
            previous.onload = () => {
                if (!finished) {
                    previous.hidden = false;
                    frame.classList.add('has-previous-plot');
                }
            };
            previous.src = saved.image;
        }
    } catch (e) { /* Storage is optional. */ }
    function rememberPlot(bytes) {
        const reader = new FileReader();
        reader.onload = () => {
            try {
                sessionStorage.setItem(previousKey, JSON.stringify({
                    script: scriptAddress, image: reader.result
                }));
            } catch (e) { /* Large images may exceed the storage quota. */ }
        };
        reader.readAsDataURL(new Blob([bytes], {type: 'image/png'}));
    }
    function showFailure(text) {
        placeholder.classList.add('plot-failed');
        message.textContent = 'Autoplot could not display the plot';
        detail.textContent = text;
        bar.hidden = true;
    }
    let failures = 0;
    async function poll() {
        try {
            const r = await fetch(progress, { cache: 'no-store' });
            if (!r.ok)
                throw Error('HTTP ' + r.status);
            const fields = (await r.text()).split('|'), state = fields[0], size = Number(fields[1]), value = Number(fields[2]);

            try {
                const cr = await fetch(consoleURL, { cache: 'no-store' });
                if (cr.ok)
                    live.textContent = await cr.text();
            }
            catch (e) {
            }
            status.textContent = fields.slice(3).join('|');
            if (size > 0 && value >= 0) {
                bar.max = size;
                bar.value = Math.min(size, value);
                status.textContent += ' · ' + Math.round(100 * bar.value / size) + '%';
            }
            else
                bar.removeAttribute('value');
            message.textContent = state === 'queued' ? 'Autoplot is waiting for a worker' : 'Autoplot is running on the server';
            detail.textContent = status.textContent;
            if (state === 'ready' || state === 'failed') {
                bar.hidden = true;
                if (state === 'ready') {
                    message.textContent = 'Autoplot is loading your plot';
                    const imageResponse = await fetch(url);
                    if (!imageResponse.ok)
                        throw Error('Image HTTP ' + imageResponse.status);
                    const bytes = await imageResponse.arrayBuffer();
                    const objectURL = URL.createObjectURL(new Blob([bytes], { type: 'image/png' }));
                    img.onload = () => {
                        URL.revokeObjectURL(objectURL);
                        finished = true;
                        previous.hidden = true;
                        frame.classList.remove('has-previous-plot');
                        rememberPlot(bytes);
                        img.hidden = false;
                        placeholder.hidden = true;
                        overlay.hidden = false;
                        clearImageSizeWhenLoaded(img);
                        try {
                            scriptCrosshair(img, bytes);
                        }
                        catch (e) {
                            console.warn(e);
                        }
                    };
                    img.onerror = () => {
                        URL.revokeObjectURL(objectURL);
                        showFailure('The server returned an unreadable image. Try Recalculate.');
                    };
                    img.src = objectURL;
                }
                else
                    showFailure(status.textContent);
                return;
            }
            failures = 0;
        }
        catch (e) {
            status.textContent = 'Waiting for server: ' + e.message;
            detail.textContent = status.textContent;
            if (++failures >= 10) {
                showFailure(status.textContent + '. Try reloading the page.');
                return;
            }
        }
        setTimeout(poll, 1500 + Math.random() * 500);
    }
    poll();
}
function metadata(buffer) {
    const d = new DataView(buffer), b = new Uint8Array(buffer), decoder = new TextDecoder('iso-8859-1');
    for (let i = 8; i + 12 <= b.length;) {
        const n = d.getUint32(i), type = decoder.decode(b.subarray(i + 4, i + 8));
        if (n > b.length - i - 12)
            break;
        if (type === 'tEXt') {
            const s = decoder.decode(b.subarray(i + 8, i + 8 + n));
            if (s.startsWith('plotInfo\0'))
                return JSON.parse(s.slice(9)).plots || [];
        }
        i += n + 12;
    }
    return [];
}
function axisValue(a, f) {
    if (a.flipped)
        f = 1 - f;
    const time = a.units === 'UTC', lo = time ? Date.parse(a.min) : Number(a.min), hi = time ? Date.parse(a.max) : Number(a.max);
    return a.type === 'log' ? Math.exp(Math.log(lo) + f * Math.log(hi / lo)) : lo + f * (hi - lo);
}
function scriptCrosshair(img, bytes) {
    const plots = metadata(bytes), canvas = document.getElementById('scriptOverlay'), box = document.getElementById('scriptReadout');
    canvas.width = img.naturalWidth;
    canvas.height = img.naturalHeight;
    const ctx = canvas.getContext('2d');
    function clear() {
        ctx.clearRect(0, 0, canvas.width, canvas.height);
        box.hidden = true;
    }
    function format(a, v) {
        return !Number.isFinite(v) ? '—' : a.units === 'UTC' ? new Date(v).toISOString() : Number(v.toPrecision(6)) + ' ' + (a.units || '');
    }
    canvas.onpointerleave = clear;
    canvas.onpointermove = e => {
        clear();
        const r = canvas.getBoundingClientRect(), x = (e.clientX - r.left) * canvas.width / r.width, y = (e.clientY - r.top) * canvas.height / r.height;
        const p = plots.find(p => x >= p.xaxis.left && x <= p.xaxis.right && y >= p.yaxis.top && y <= p.yaxis.bottom);
        if (!p)
            return;
        const a = p.xaxis, b = p.yaxis;
        box.textContent = format(a, axisValue(a, (x - a.left) / (a.right - a.left))) + '\n' + format(b, axisValue(b, (b.bottom - y) / (b.bottom - b.top)));
        box.hidden = false;
        box.style.left = Math.max(0, Math.min(r.width - box.offsetWidth, e.clientX - r.left + 12)) + 'px';
        box.style.top = Math.max(0, Math.min(r.height - box.offsetHeight, e.clientY - r.top + 12)) + 'px';
        ctx.strokeStyle = '#444';
        ctx.setLineDash([4, 3]);
        ctx.beginPath();
        ctx.moveTo(x, b.top);
        ctx.lineTo(x, b.bottom);
        ctx.moveTo(a.left, y);
        ctx.lineTo(a.right, y);
        ctx.stroke();
    };
}

/* Recent script addresses are local to this browser, not the server. */
function startScriptAddress() {
    const field = document.getElementById('scriptAddress');
    const list = document.getElementById('scriptHistory');
    const key = 'autoplot.scriptHistory.v1:' + location.pathname;
    let recent = [];
    try {
        const saved = JSON.parse(localStorage.getItem(key) || '[]');
        if (Array.isArray(saved))
            recent = saved.filter(value => typeof value === 'string');
    } catch (e) { /* Storage may be disabled. */ }
    function save() {
        try { localStorage.setItem(key, JSON.stringify(recent)); }
        catch (e) { /* Navigation still works without storage. */ }
    }
    function refresh() {
        list.textContent = '';
        list.add(new Option('Recent scripts', ''));
        recent.forEach(address => {
            const option = document.createElement('option');
            option.value = address;
            option.textContent = address;
            list.appendChild(option);
        });
        if (recent.length) list.add(new Option('Clear history', '__clear__'));
    }
    // Avoid persisting addresses with credentials or query tokens.
    function remember(address) {
        try {
            const url = new URL(address);
            if (!['http:', 'https:', 'ftp:'].includes(url.protocol) ||
                    url.username || url.password || url.search || url.hash)
                return;
        } catch (e) { return; }
        recent = [address].concat(recent.filter(value => value !== address)).slice(0, 50);
        save();
    }
    remember(field.value);
    refresh();
    list.addEventListener('change', () => {
        if (list.value === '__clear__') {
            recent = [];
            save();
            refresh();
        } else if (list.value) {
            field.value = list.value;
            list.selectedIndex = 0;
            field.focus();
        }
    });
}
