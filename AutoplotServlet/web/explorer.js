'use strict';
const $ = id => document.getElementById(id), examples = { slow: 'https://github.com/autoplot/dev/blob/master/bugs/2025/20251231/slow5.jyds?timerange=2026-12-07', storm: 'vap+cdaweb:ds=OMNI2_H0_MRG1HR&id=DST1800&timerange=Mar+2003', temperature: 'http://jfaden.net/~jbf/1wire/data/2007/0B000800408DD710.$Y$m$d.d2s?timerange=20071210', vap: 'http://autoplot.org/data/autoplot-applet.vap' };
let current = null, history = [], plots = [], mode = 'zoom', controller = null, generation = 0, imageURL = null, drag = null, wheelTimer = null;
function params(view, format = 'image/png') {
    const p = new URLSearchParams({ format });
    p.set(/\.vap(?:\?|$)/i.test(view.uri) ? 'vap' : 'url', view.uri);
    if (!/\.vap(?:\?|$)/i.test(view.uri)) {
        p.set('width', '1050');
        p.set('height', '550');
        p.set('autolayout', 'true');
    }
    if (view.time)
        p.set('timeRange', view.time);
    if (view.x)
        p.set('plot.xaxis.range', view.x);
    if (view.y)
        p.set('plot.yaxis.range', view.y);
    return p;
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
async function render(view, remember = true) {
    clearTimeout(wheelTimer);
    if (controller)
        controller.abort();
    const g = ++generation, c = new AbortController();
    controller = c;
    const token = Date.now() + '-' + g, start = Date.now();
    $('error').hidden = true;
    $('progress').hidden = false;
    $('stop').disabled = false;
    showProgress('Requesting plot…');
    $('status').textContent = 'Rendering';
    $('elapsed').textContent = '0 s';
    let polling = false;
    const timer = setInterval(async () => {
        if (g !== generation || polling)
            return;
        $('elapsed').textContent = Math.floor((Date.now() - start) / 1000) + ' s';
        polling = true;
        try {
            const r = await fetch('explorer-progress.jsp', { cache: 'no-store', signal: c.signal });
            const s = (await r.text()).trim();
            if (g === generation && s.startsWith(token + '|')) {
                showProgress(s.slice(token.length + 1));
            }
        }
        catch (e) {
        }
        finally {
            polling = false;
        }
    }, 500);
    try {
        const p = params(view);
        p.set('webProgress', token);
        if (/\/slow5\.jyds(?:\?|$)/.test(view.uri))
            p.set('process', 'nop');
        const r = await fetch('SimpleServlet?' + p, { signal: c.signal });
        if (!r.ok || !(r.headers.get('content-type') || '').includes('image/png')) {
            const raw = await r.text();
            const doc = new DOMParser().parseFromString(raw, 'text/html');
            throw Error('Server response ' + r.status + ': ' + (doc.body.textContent || raw).trim().slice(0, 1800));
        }
        const buffer = await r.arrayBuffer();
        let nextPlots = [];
        try {
            nextPlots = metadata(buffer);
        }
        catch (e) {
            console.warn('Plot metadata unavailable', e);
        }
        const url = URL.createObjectURL(new Blob([buffer], { type: 'image/png' }));
        const img = new Image();
        img.src = url;
        try {
            await img.decode();
        }
        catch (e) {
            URL.revokeObjectURL(url);
            throw e;
        }
        if (g !== generation) {
            URL.revokeObjectURL(url);
            return;
        }
        if (remember && current)
            history.push(current);
        current = { ...view };
        plots = nextPlots;
        if (imageURL)
            URL.revokeObjectURL(imageURL);
        imageURL = url;
        $('plot').src = url;
        $('frame').hidden = false;
        $('empty').hidden = true;
        $('overlay').width = img.naturalWidth;
        $('overlay').height = img.naturalHeight;
        const a = plots[0]?.xaxis;
        $('range').value = a?.units === 'UTC' ? a.min + '/' + a.max : (view.time || '');
        $('status').textContent = 'Rendered in ' + ((Date.now() - start) / 1000).toFixed(1) + ' s · ' + (plots.length ? plots.length + ' plot(s)' : 'axis metadata unavailable');
    }
    catch (e) {
        if (g !== generation)
            return;
        if (e.name === 'AbortError') {
            $('status').textContent = 'Stopped waiting; server may still be rendering';
        }
        else {
            $('error').textContent = e.message;
            $('error').hidden = false;
            $('status').textContent = 'Plot failed';
        }
    }
    finally {
        clearInterval(timer);
        if (g === generation) {
            $('progress').hidden = true;
            $('stop').disabled = true;
            controller = null;
        }
    }
}
function showProgress(s) {
    const bar = $('bar');
    if (s.startsWith('MON|')) {
        const parts = s.split('|'), size = Number(parts[1]), value = Number(parts[2]);
        const known = size > 0 && value >= 0;
        bar.classList.toggle('determinate', known);
        bar.style.width = known ? Math.max(0, Math.min(100, 100 * value / size)) + '%' : '';
        $('stage').textContent = parts.slice(3).join('|') + (known ? ' — ' + Math.floor(100 * value / size) + '%' : '');
    }
    else {
        bar.classList.remove('determinate');
        bar.style.width = '';
        $('stage').textContent = stageLabel(s);
    }
}
function stageLabel(s) {
    if (s.includes('setDataSource') || s.includes('got data source'))
        return 'Loading data and preparing plot…';
    if (s.includes('opened vap'))
        return 'Loading VAP datasets…';
    if (s.includes('Style') || s.includes('Output') || s.includes('output'))
        return 'Rendering graphics…';
    if (s.includes('request') || s.includes('parameters') || s.includes('model'))
        return 'Preparing Autoplot…';
    return s;
}
function initial() {
    return { uri: $('uri').value.trim() };
}
function axisValue(a, f) {
    if (a.flipped)
        f = 1 - f;
    const time = a.units === 'UTC', lo = time ? Date.parse(a.min) : Number(a.min), hi = time ? Date.parse(a.max) : Number(a.max);
    return a.type === 'log' ? Math.exp(Math.log(lo) + f * Math.log(hi / lo)) : lo + f * (hi - lo);
}
function axisRange(a, f1, f2) {
    const v = [axisValue(a, f1), axisValue(a, f2)].sort((x, y) => x - y);
    if (!v.every(Number.isFinite) || v[0] === v[1])
        return null;
    if (a.units === 'UTC') {
        try {
            return v.map(x => new Date(x).toISOString()).join('/');
        }
        catch (e) {
            return null;
        }
    }
    return v.join(' to ');
}
function change(p, f1, f2, y1, y2) {
    if (!current)
        return;
    const x = axisRange(p.xaxis, f1, f2);
    if (!x)
        return;
    const v = { ...current };
    if (p.xaxis.units === 'UTC') {
        v.time = x;
        delete v.x;
    }
    else if (p === plots[0])
        v.x = x;
    else
        return;
    if (p === plots[0] && y1 !== undefined) {
        const y = axisRange(p.yaxis, y1, y2);
        if (y && p.yaxis.units !== 'UTC')
            v.y = y;
    }
    render(v);
}
const canvas = $('overlay'), ctx = canvas.getContext('2d');
function point(e) {
    const r = canvas.getBoundingClientRect();
    return { x: (e.clientX - r.left) * canvas.width / r.width, y: (e.clientY - r.top) * canvas.height / r.height };
}
function hit(q) {
    return plots.find(p => q.x >= p.xaxis.left && q.x <= p.xaxis.right && q.y >= p.yaxis.top && q.y <= p.yaxis.bottom);
}
function fx(p, q) {
    return (q.x - p.xaxis.left) / (p.xaxis.right - p.xaxis.left);
}
function fy(p, q) {
    return (p.yaxis.bottom - q.y) / (p.yaxis.bottom - p.yaxis.top);
}
function clear() {
    ctx.clearRect(0, 0, canvas.width, canvas.height);
    $('readout').hidden = true;
}
function format(a, v) {
    return !Number.isFinite(v) ? '—' : a.units === 'UTC' ? new Date(v).toISOString() : Number(v.toPrecision(6)) + ' ' + (a.units || '');
}
canvas.onpointerdown = e => {
    const q = point(e), p = hit(q);
    if (!p || mode === 'cross' || e.button !== 0)
        return;
    drag = { q, p };
    canvas.setPointerCapture(e.pointerId);
};
canvas.onpointermove = e => {
    const q = point(e), p = drag?.p || hit(q);
    clear();
    if (!p)
        return;
    const xText = format(p.xaxis, axisValue(p.xaxis, fx(p, q))), yText = format(p.yaxis, axisValue(p.yaxis, fy(p, q)));
    if (!drag) {
        const box = $('readout');
        box.textContent = xText + '\n' + yText;
        box.hidden = false;
        const r = canvas.getBoundingClientRect(), x = q.x * r.width / canvas.width, y = q.y * r.height / canvas.height;
        box.style.left = Math.max(0, Math.min(r.width - box.offsetWidth, x + 12 + box.offsetWidth > r.width ? x - box.offsetWidth - 12 : x + 12)) + 'px';
        box.style.top = Math.max(0, Math.min(r.height - box.offsetHeight, y + 12 + box.offsetHeight > r.height ? y - box.offsetHeight - 12 : y + 12)) + 'px';
    }
    ctx.strokeStyle = '#087f83';
    ctx.lineWidth = 1;
    ctx.setLineDash([5, 4]);
    if (drag && mode === 'zoom') {
        ctx.fillStyle = '#087f8320';
        ctx.fillRect(drag.q.x, drag.q.y, q.x - drag.q.x, q.y - drag.q.y);
        ctx.strokeRect(drag.q.x, drag.q.y, q.x - drag.q.x, q.y - drag.q.y);
    }
    else {
        ctx.beginPath();
        ctx.moveTo(q.x, p.yaxis.top);
        ctx.lineTo(q.x, p.yaxis.bottom);
        ctx.moveTo(p.xaxis.left, q.y);
        ctx.lineTo(p.xaxis.right, q.y);
        ctx.stroke();
    }
};
canvas.onpointerup = e => {
    if (!drag)
        return;
    const { q, p } = drag, end = point(e);
    drag = null;
    clear();
    if (Math.abs(end.x - q.x) < 5)
        return;
    if (mode === 'pan') {
        const d = fx(p, q) - fx(p, end);
        change(p, d, 1 + d);
    }
    else {
        const clamp = x => Math.max(0, Math.min(1, x));
        const vertical = Math.abs(end.y - q.y) > 8;
        change(p, clamp(fx(p, q)), clamp(fx(p, end)), vertical ? clamp(fy(p, q)) : undefined, vertical ? clamp(fy(p, end)) : undefined);
    }
};
canvas.onpointercancel = () => {
    drag = null;
    clear();
};
canvas.onpointerleave = () => {
    if (!drag)
        clear();
};
canvas.addEventListener('wheel', e => {
    const q = point(e), p = hit(q);
    if (!p)
        return;
    e.preventDefault();
    const f = fx(p, q), scale = e.deltaY > 0 ? 1.5 : 0.67;
    clearTimeout(wheelTimer);
    wheelTimer = setTimeout(() => change(p, f * (1 - scale), f + (1 - f) * scale), 160);
}, { passive: false });
$('form').onsubmit = e => {
    e.preventDefault();
    render(initial());
};
document.querySelectorAll('[data-example]').forEach(b => b.onclick = () => {
    $('uri').value = examples[b.dataset.example];
    render(initial());
});
$('apply').onclick = () => render({ ...initial(), time: $('range').value.trim() });
$('range').onkeydown = e => {
    if (e.key === 'Enter')
        $('apply').click();
};
$('reset').onclick = () => render(initial());
$('back').onclick = () => {
    if (history.length) {
        const v = history.pop();
        $('uri').value = v.uri;
        render(v, false);
    }
};
$('prev').onclick = () => {
    if (plots[0]?.xaxis.units === 'UTC')
        change(plots[0], -1, 0);
};
$('next').onclick = () => {
    if (plots[0]?.xaxis.units === 'UTC')
        change(plots[0], 1, 2);
};
for (const m of ['zoom', 'pan', 'cross'])
    $(m).onclick = () => {
        mode = m;
        for (const n of ['zoom', 'pan', 'cross'])
            $(n).classList.toggle('selected', n === m);
        canvas.style.cursor = m === 'pan' ? 'grab' : 'crosshair';
    };
$('stop').onclick = () => controller?.abort();
$('png').onclick = () => {
    if (imageURL) {
        const a = document.createElement('a');
        a.href = imageURL;
        a.download = 'autoplot.png';
        a.click();
    }
};
for (const [id, format] of [['pdf', 'application/pdf'], ['svg', 'image/svg+xml']])
    $(id).onclick = () => {
        if (current)
            window.open('SimpleServlet?' + params(current, format), '_blank', 'noopener');
    };
render(initial());
