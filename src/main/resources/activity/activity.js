(() => {
    'use strict';

    const fields = ['joins', 'firstJoins', 'homeViews', 'tourViews'];
    const tableFields = ['totalPlayers', ...fields];
    const seriesNames = { totalPlayers: 'Total players', joins: 'All joins', firstJoins: 'First-time joins', homeViews: 'Homepage views', tourViews: 'Tour views' };
    const byId = (id) => document.getElementById(id);
    const status = byId('load-status');
    const refresh = byId('refresh');
    const buttons = [...document.querySelectorAll('.range-button')];
    const dayMs = 24 * 60 * 60 * 1000;
    const gameStaleMs = 15 * 60 * 1000;
    const svgNamespace = 'http://www.w3.org/2000/svg';
    const number = new Intl.NumberFormat('en-US');
    const compactNumber = new Intl.NumberFormat('en-US', { notation: 'compact', maximumFractionDigits: 1 });
    const longDate = new Intl.DateTimeFormat('en-US', {
        dateStyle: 'medium', timeZone: 'UTC'
    });
    const shortDate = new Intl.DateTimeFormat('en-US', {
        month: 'short', day: 'numeric', timeZone: 'UTC'
    });
    const utcTime = new Intl.DateTimeFormat('en-US', {
        month: 'short', day: 'numeric', year: 'numeric', hour: 'numeric', minute: '2-digit',
        timeZone: 'UTC', timeZoneName: 'short'
    });
    let range = 30;
    let data;
    let loading = false;

    function readActivity(payload) {
        if (!payload || !Array.isArray(payload.days) || payload.days.length < 1 || payload.days.length > 90) {
            throw new Error('Invalid activity days');
        }
        for (const key of ['gameUpdatedAt', 'webUpdatedAt']) {
            const timestamp = payload[key];
            if (timestamp !== null && (typeof timestamp !== 'string' || !timestamp.endsWith('Z') || !Number.isFinite(Date.parse(timestamp)))) {
                throw new Error('Invalid activity timestamp');
            }
        }
        let previous;
        for (const day of payload.days) {
            const date = day?.date;
            if (typeof date !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(date)) {
                throw new Error('Invalid activity date');
            }
            const utc = Date.parse(date);
            if (!Number.isFinite(utc) || new Date(utc).toISOString().slice(0, 10) !== date ||
                (previous !== undefined && utc !== previous + dayMs)) {
                throw new Error('Invalid sequence of activity dates');
            }
            previous = utc;
            for (const field of tableFields) {
                if (day[field] !== null && (!Number.isSafeInteger(day[field]) || day[field] < 0)) {
                    throw new Error('Invalid activity count');
                }
            }
        }
        return payload;
    }

    function showStatus(message, error = false) {
        status.textContent = message;
        status.classList.toggle('is-error', error);
    }

    function renderSource(target, timestamp, game) {
        const state = document.createElement('strong');
        state.className = 'source-state';
        if (!timestamp) {
            state.textContent = game ? 'No snapshot reported.' : 'No website data reported.';
            state.classList.add('is-warning');
            target.replaceChildren(state);
            return;
        }
        const lastUpdated = Date.parse(timestamp);
        const stale = game && Date.now() - lastUpdated > gameStaleMs;
        state.textContent = stale ? 'Snapshot is stale.' : 'Reporting.';
        state.classList.toggle('is-warning', stale);
        const time = document.createElement('time');
        time.dateTime = timestamp;
        time.textContent = utcTime.format(lastUpdated);
        target.replaceChildren(state, game ? ' Last snapshot: ' : ' Last update: ', time, '.');
        if (stale) target.append(' More than 15 minutes old; server counts may be incomplete.');
    }

    function renderTotal(rows, field) {
        const reported = rows.filter((day) => day[field] !== null);
        const total = reported.reduce((sum, day) => sum + BigInt(day[field]), 0n);
        byId(`${field}-total`).textContent = reported.length ? number.format(total) : '—';
        byId(`${field}-coverage`).textContent = reported.length ?
            `${reported.length} of ${rows.length} days reported` : 'No reported counts';
    }

    function svgNode(parent, type, attributes, text) {
        const node = document.createElementNS(svgNamespace, type);
        for (const [name, value] of Object.entries(attributes)) node.setAttribute(name, value);
        if (text !== undefined) node.textContent = text;
        parent.append(node);
        return node;
    }

    function renderChart(target, rows, series) {
        target.replaceChildren();
        const values = rows.flatMap((day) => series.map((field) => day[field])).filter((value) => value !== null);
        if (!values.length) {
            const empty = document.createElement('p');
            empty.className = 'chart-empty';
            empty.textContent = 'No counts reported in this range.';
            target.append(empty);
            return;
        }
        const bounds = { left: 66, right: 587, bottom: 176, top: 19 };
        const graphHeight = bounds.bottom - bounds.top;
        const last = rows.length - 1;
        const xAt = (index) => last ? bounds.left + (bounds.right - bounds.left) * index / last : (bounds.left + bounds.right) / 2;
        const plot = svgNode(target, 'svg', { viewBox: '0 0 600 216', 'aria-hidden': 'true' });
        const max = Math.max(...values);
        const min = series[0] === 'totalPlayers' ? Math.min(...values) : 0;
        const stepEstimate = Math.max(1, (max - min) / 4);
        const magnitude = 10 ** Math.floor(Math.log10(stepEstimate));
        const step = [1, 2, 5, 10].find((unit) => unit * magnitude >= stepEstimate) * magnitude;
        const floor = Math.max(0, Math.floor(min / step) * step - (min === max ? step : 0));
        const ticks = Math.max(1, Math.ceil((max - floor) / step));
        const span = ticks * step;
        for (let tick = 0; tick <= ticks; tick++) {
            const y = bounds.bottom - graphHeight * tick / ticks;
            const value = floor + tick * step;
            svgNode(plot, 'line', { x1: bounds.left, y1: y, x2: bounds.right, y2: y, class: 'axis-line' });
            svgNode(plot, 'text', {
                x: bounds.left - 8, y, 'text-anchor': 'end', 'dominant-baseline': 'middle', class: 'axis-label'
            }, value >= 10000 ? compactNumber.format(value) : number.format(value));
        }
        series.forEach((field, seriesIndex) => {
            const group = svgNode(plot, 'g', { class: seriesIndex === 0 ? 'series-primary' : 'series-secondary' });
            const line = svgNode(group, 'path', { class: 'trend-line' });
            const segments = [];
            rows.forEach((day, index) => {
                if (day[field] === null) return;
                const cx = xAt(index);
                const cy = bounds.bottom - graphHeight * (day[field] - floor) / span;
                const connected = index > 0 && rows[index - 1][field] !== null;
                segments.push(`${connected ? 'L' : 'M'}${cx},${cy}`);
                const point = svgNode(group, 'circle', { cx, cy, r: index === last ? 4.5 : 3,
                    class: index === last ? 'trend-point partial-point' : 'trend-point' });
                svgNode(point, 'title', {}, `${longDate.format(Date.parse(day.date))} · ${seriesNames[field]}: ${number.format(day[field])}${index === last ? ' (so far)' : ''}`);
            });
            line.setAttribute('d', segments.join(' '));
        });
        const middle = Math.round(last / 2);
        const labels = new Set([0, middle, last]);
        if (rows.length >= 14) {
            labels.add(Math.round(last / 4));
            labels.add(Math.round(last * 3 / 4));
        }
        labels.forEach((index) => {
            const edge = index === 0 || index === last;
            svgNode(plot, 'text', {
                x: xAt(index),
                y: 206, 'text-anchor': index === 0 ? 'start' : index === last ? 'end' : 'middle',
                class: edge || index === middle ? 'axis-label' : 'axis-label axis-extra'
            }, shortDate.format(Date.parse(rows[index].date)));
        });
    }

    function renderTable(rows) {
        const table = document.createDocumentFragment();
        for (const day of [...rows].reverse()) {
            const row = document.createElement('tr');
            const heading = document.createElement('th');
            heading.scope = 'row';
            const time = document.createElement('time');
            time.dateTime = day.date;
            time.textContent = longDate.format(Date.parse(day.date));
            heading.append(time);
            if (day === rows.at(-1)) {
                const partial = document.createElement('span');
                partial.className = 'partial-label';
                partial.textContent = 'Today · partial';
                heading.append(' ', partial);
            }
            row.append(heading);
            for (const field of tableFields) {
                const cell = document.createElement('td');
                cell.textContent = day[field] === null ? '—' : number.format(day[field]);
                row.append(cell);
            }
            table.append(row);
        }
        byId('daily-counts').replaceChildren(table);
    }

    function render() {
        const rows = data.days.slice(-range);
        const start = longDate.format(Date.parse(rows[0].date));
        const end = longDate.format(Date.parse(rows.at(-1).date));
        byId('period').textContent = start === end ? `${start} (UTC)` : `${start} – ${end} (UTC)`;
        renderSource(byId('game-source'), data.gameUpdatedAt, true);
        renderSource(byId('web-source'), data.webUpdatedAt, false);
        fields.forEach((field) => renderTotal(rows, field));
        const latest = rows.findLast(day => day.totalPlayers !== null);
        byId('growth-total').textContent = latest ? number.format(latest.totalPlayers) : '—';
        const gained = rows.reduce((sum, day) => sum + BigInt(day.firstJoins ?? 0), 0n);
        byId('growth-change').textContent = latest ? `+${number.format(gained)} in this view · last count ${shortDate.format(Date.parse(latest.date))}` : 'No player counts reported in this range';
        renderChart(byId('growth-chart'), rows, ['totalPlayers']);
        renderChart(byId('game-chart'), rows, fields.slice(0, 2));
        renderChart(byId('web-chart'), rows, fields.slice(2));
        renderTable(rows);
        byId('activity').hidden = false;
    }

    async function load() {
        if (loading) return;
        loading = true;
        refresh.setAttribute('aria-disabled', 'true');
        refresh.textContent = 'Refreshing…';
        showStatus(data ? 'Refreshing activity…' : 'Loading activity…');
        const controller = new AbortController();
        const timeout = window.setTimeout(() => controller.abort(), 10000);
        try {
            const response = await fetch('/admin/password?asset=data', {
                cache: 'no-store', headers: { Accept: 'application/json' }, signal: controller.signal
            });
            if (!response.ok) throw new Error('Activity request failed');
            data = readActivity(await response.json());
            render();
            showStatus('Activity loaded.');
            refresh.textContent = 'Refresh data';
        } catch {
            showStatus(data ? 'Could not refresh activity. Still showing the last successful response.' :
                'Could not load activity. Try again in a moment.', true);
            refresh.textContent = 'Retry';
        } finally {
            window.clearTimeout(timeout);
            refresh.removeAttribute('aria-disabled');
            loading = false;
        }
    }

    for (const button of buttons) {
        button.addEventListener('click', () => {
            range = Number(button.dataset.days);
            buttons.forEach((control) => control.setAttribute('aria-pressed', String(control === button)));
            if (data) render();
        });
    }
    refresh.addEventListener('click', load);
    load();
})();
