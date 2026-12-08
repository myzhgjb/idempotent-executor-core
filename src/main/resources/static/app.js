/* 幂等执行器 · 工作台前端
 * 纯原生 JS，无构建、无 CDN 依赖，离线可跑。
 */

const STAGES = [
    { key: 'SUBMITTED', label: '提交' },
    { key: 'LEDGER_LOOKUP', label: '查账本' },
    { key: 'EXECUTED', label: '执行外部动作' },
    { key: 'LEDGER_COMMITTED', label: '落账 DONE' }
];

const STATUS_META = {
    RUNNING: ['amber', 'RUNNING 待对账'],
    DONE: ['green', 'DONE 已完成'],
    FAILED: ['red', 'FAILED 可重试']
};

const SOURCE_META = {
    EXECUTED: ['green', '真实执行'],
    CACHED: ['gray', '命中缓存'],
    RECONCILED: ['blue', '对账认账'],
    CRASHED: ['red', '半提交']
};

const state = {
    dashboard: null,
    ledger: [],
    lastOutcome: null
};

/* ---------------- 基础工具 ---------------- */

async function api(path, options = {}) {
    const opts = Object.assign({ headers: { 'Content-Type': 'application/json' } }, options);
    const res = await fetch(path, opts);
    const text = await res.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch (e) { data = { message: text }; }
    if (!res.ok) throw new Error((data && data.message) || ('请求失败 ' + res.status));
    return data;
}

function toast(msg, isErr = false) {
    const el = document.getElementById('toast');
    el.textContent = msg;
    el.className = 'toast show' + (isErr ? ' err' : '');
    clearTimeout(el._timer);
    el._timer = setTimeout(() => { el.className = 'toast'; }, 3400);
}

function esc(s) {
    if (s === null || s === undefined) return '';
    return String(s).replace(/[&<>"']/g, c => ({
        '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
    })[c]);
}

function badge(text, color) {
    return `<span class="badge ${color}">${esc(text)}</span>`;
}

function clock(iso) {
    if (!iso) return '--';
    const d = new Date(iso);
    if (isNaN(d.getTime())) return String(iso);
    const p = n => String(n).padStart(2, '0');
    return `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
}

/* ---------------- 数据加载 ---------------- */

async function reload() {
    const [dashboard, ledger] = await Promise.all([api('/api/dashboard'), api('/api/ledger')]);
    state.dashboard = dashboard;
    state.ledger = ledger;
    state.lastOutcome = dashboard.lastOutcome || null;
    render();
}

/* ---------------- 渲染 ---------------- */

function render() {
    const d = state.dashboard || {};
    document.getElementById('ledgerBadge').textContent = '账本 ' + (d.ledgerSize || 0) + ' 条';
    document.getElementById('execBadge').textContent = '外部执行 ' + (d.businessExecutions || 0) + ' 次';
    document.getElementById('cacheBadge').textContent = '缓存命中 ' + (d.cacheHits || 0) + ' 次';

    renderKpis();
    renderPipeline();
    renderResults();
    renderLedger();
    renderExternal(d);
}

function renderKpis() {
    const d = state.dashboard || {};
    const items = [
        { label: '提交次数', value: d.submitCount || 0, foot: '包含缓存命中的重复提交' },
        { label: '业务实际执行', value: d.businessExecutions || 0, foot: '外部真正发生的副作用次数' },
        { label: '外部记录', value: d.externalRecords || 0, foot: '按联合主键去重后的条数' },
        { label: '缓存命中', value: d.cacheHits || 0, foot: '账本 DONE，直接返回历史结果' },
        { label: '对账命中', value: d.reconcileHits || 0, foot: 'RUNNING 经对账确认已成功' }
    ];
    document.getElementById('kpis').innerHTML = items.map(i => `
        <div class="kpi">
            <div class="label">${esc(i.label)}</div>
            <div class="value">${i.value}</div>
            <div class="foot">${esc(i.foot)}</div>
        </div>`).join('');
}

function renderPipeline() {
    const box = document.getElementById('pipeline');
    const outcome = state.lastOutcome;
    const stages = outcome ? outcome.stages : [];
    const lastStage = stages.length ? stages[stages.length - 1].name : null;

    box.innerHTML = STAGES.map((s, i) => {
        const found = stages.filter(x => x.name === s.key).pop();
        let cls = 'pipe-step';
        if (!found) cls += ' skipped';
        else if (s.key === lastStage) cls += ' active';
        else cls += ' done';
        return `<div class="${cls}">
            <div class="ps-no">${i + 1}</div>
            <div class="ps-label">${esc(s.label)}</div>
            <div class="ps-note">${esc(found ? found.note : '本次未走到（命中缓存或已提前返回）')}</div>
            <div class="ps-time">${found ? '+' + found.offsetMs + ' ms' : '—'}</div>
        </div>`;
    }).join('');

    const hint = document.getElementById('pipeHint');
    if (outcome) {
        const meta = SOURCE_META[outcome.source] || ['gray', outcome.source];
        hint.innerHTML = `${badge(meta[1], meta[0])} ${esc(outcome.message || '')}`;
    } else {
        hint.textContent = '提交 → 查账本 → 执行 → 落账';
    }
}

function roundChips(rounds) {
    if (!rounds) return '';
    return `<div class="rounds">` + rounds.map(r => {
        const cls = r.executed ? 'round exec' : 'round cached';
        return `<span class="${cls}">第 ${r.round} 次 · ${esc(r.source)}${r.extId ? ' · ' + esc(r.extId) : ''}</span>`;
    }).join('') + `</div>`;
}

function renderResults() {
    const d = state.dashboard || {};
    const three = d.lastThree;
    const conc = d.lastConcurrent;
    const split = d.lastSplit;
    const cards = [];

    if (three) {
        cards.push(`<div class="result-card ok">
            <div class="rc-title"><span>连续提交 3 次 · ${esc(three.businessKey)}</span>${badge('幂等生效', 'green')}</div>
            <div class="rc-num">${three.executedThisRun}<small>次业务动作实际执行</small></div>
            <div class="rc-foot">外部记录 ${three.recordsAddedThisRun} 条 · 累计执行 ${three.totalExecutions} 次 / 外部记录 ${three.totalExternalRecords} 条</div>
            ${roundChips(three.rounds)}
        </div>`);
    }
    if (conc) {
        cards.push(`<div class="result-card">
            <div class="rc-title"><span>并发 ${conc.threads} 个同 key 请求</span>${badge(conc.executedTimes === 1 ? '只放行 1 个' : '异常', conc.executedTimes === 1 ? 'blue' : 'red')}</div>
            <div class="rc-num">${conc.executedTimes}<small>次真实执行 / ${conc.completed} 个请求</small></div>
            <div class="rc-foot">排队等锁 ${conc.blockedWaits} 次 · 外部记录 ${conc.externalRecords} 条 · 来源分布 ${
                Object.entries(conc.sources || {}).map(([k, v]) => k + '×' + v).join('、')}</div>
        </div>`);
    }
    if (split) {
        cards.push(`<div class="result-card warn">
            <div class="rc-title"><span>半提交：外部已建单、账本未 DONE</span>${badge('账本 ' + esc(split.ledgerStatus), 'amber')}</div>
            <div class="rc-num">${split.executions}<small>次外部执行（累计）</small></div>
            <div class="rc-foot">${esc(split.note)}</div>
        </div>`);
    }
    if (!cards.length) {
        cards.push(`<div class="result-card">
            <div class="rc-title"><span>还没有操作</span>${badge('等待提交', 'gray')}</div>
            <div class="rc-num">—</div>
            <div class="rc-foot">点左侧「连续提交 3 次」看业务动作只执行 1 次</div>
        </div>`);
    }
    document.getElementById('resultArea').innerHTML = cards.join('');
}

function renderLedger() {
    const box = document.getElementById('ledgerBox');
    const rows = state.ledger || [];
    document.getElementById('ledgerSub').textContent = rows.length + ' 条';
    if (!rows.length) {
        box.innerHTML = '<div class="empty">账本还是空的</div>';
        return;
    }
    box.innerHTML = `<table class="data-table">
        <thead><tr>
            <th style="width:150px">幂等键</th><th>业务键</th><th style="width:150px">状态</th>
            <th>结果</th><th style="width:110px">更新时间</th>
        </tr></thead>
        <tbody>` + rows.map(r => {
        const meta = STATUS_META[r.status] || ['gray', r.status];
        return `<tr>
            <td class="mono">${esc(r.key)}</td>
            <td>${esc(r.businessKey)}</td>
            <td>${badge(meta[1], meta[0])}</td>
            <td>${r.result ? esc(r.result) : (r.error ? esc(r.error) : '—')}</td>
            <td class="time">${esc(clock(r.updatedAt))}</td>
        </tr>`;
    }).join('') + `</tbody></table>`;
}

function renderExternal(d) {
    const box = document.getElementById('externalBox');
    const records = d.externalRecordsList || [];
    if (!records.length) {
        // 后端未提供列表时退回用计数展示
        box.innerHTML = `<div class="table-wrap" style="padding:14px 16px">
            ${badge('外部记录 ' + (d.externalRecords || 0) + ' 条', 'gray')}
            <span style="font-size:12px;color:#64748b;margin-left:8px">真实执行 ${d.businessExecutions || 0} 次，重复请求被外部去重 ${d.duplicateAttempts || 0} 次</span>
        </div>`;
        return;
    }
    box.innerHTML = `<table class="data-table">
        <thead><tr><th>外部单号</th><th>业务键</th><th>金额</th><th>创建时间</th></tr></thead>
        <tbody>` + records.map(r => `<tr>
            <td class="mono">${esc(r.extId)}</td>
            <td>${esc(r.businessKey)}</td>
            <td class="mono">¥${esc(r.amountYuan)}</td>
            <td class="time">${esc(clock(r.createdAt))}</td>
        </tr>`).join('') + `</tbody></table>`;
}

/* ---------------- 操作 ---------------- */

function payload() {
    return {
        businessKey: document.getElementById('bk').value.trim(),
        content: document.getElementById('content').value.trim(),
        amountYuan: document.getElementById('amount').value.trim()
    };
}

async function act(path, button, onDone) {
    const label = button.textContent;
    button.disabled = true;
    button.textContent = '处理中…';
    try {
        const r = await api(path, { method: 'POST', body: JSON.stringify(payload()) });
        await reload();
        onDone(r);
    } catch (e) {
        toast(e.message, true);
    } finally {
        button.disabled = false;
        button.textContent = label;
    }
}

document.getElementById('btnOnce').addEventListener('click', (e) => {
    act('/api/submit', e.target, (r) => {
        const o = r.outcome;
        toast(`${o.source === 'EXECUTED' ? '首次执行' : (o.source === 'CACHED' ? '命中缓存，未重复执行' : o.source)}：外部执行 ${r.executions} 次 / 外部记录 ${r.externalRecords} 条`);
    });
});

document.getElementById('btnThree').addEventListener('click', (e) => {
    act('/api/submit-three', e.target, (r) => {
        toast(`连续提交 3 次 → 业务动作实际执行 ${r.executedThisRun} 次，外部记录 ${r.recordsAddedThisRun} 条`);
    });
});

document.getElementById('btnConcurrent').addEventListener('click', (e) => {
    act('/api/concurrent?threads=5', e.target, (r) => {
        toast(`并发 ${r.threads} 个请求 → 只有 ${r.executedTimes} 个真正执行`);
    });
});

document.getElementById('btnSplit').addEventListener('click', (e) => {
    act('/api/split-brain', e.target, (r) => {
        toast(`已模拟半提交：外部建单 ${r.outcome.extId}，账本状态 ${r.ledgerStatus}`);
    });
});

document.getElementById('btnReset').addEventListener('click', async () => {
    try {
        await api('/api/reset', { method: 'POST' });
        await reload();
        toast('演示数据已重置');
    } catch (e) {
        toast(e.message, true);
    }
});

/* ---------------- 启动 ---------------- */

(async function boot() {
    try {
        await reload();
    } catch (e) {
        toast('初始化失败：' + e.message, true);
    }
})();
