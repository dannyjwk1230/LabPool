const poolPicker = document.querySelector("[data-pool-picker]");
const templatePicker = document.querySelector("[data-template-picker]");
if (poolPicker && templatePicker) {
    const filterTemplates = () => {
        const server = poolPicker.selectedOptions[0]?.dataset.server;
        for (const option of templatePicker.options) {
            option.hidden = Boolean(option.dataset.server && option.dataset.server !== server);
            option.disabled = option.hidden;
        }
        if (templatePicker.selectedOptions[0]?.disabled) templatePicker.value = "";
    };
    poolPicker.addEventListener("change", filterTemplates);
    filterTemplates();
    const restored = Array.from(templatePicker.options)
        .find(option => option.value === templatePicker.dataset.restoreTemplate && !option.disabled);
    if (restored) restored.selected = true;
}

const requestForm = document.querySelector("[data-request-capacity]");
if (requestForm) {
    const fields = ["vcpus", "memoryGib", "disk"].map(name => requestForm.elements.namedItem(name));
    const participants = requestForm.elements.namedItem("participants");
    const totalOutput = requestForm.querySelector("[data-request-total]");
    const freeOutput = requestForm.querySelector("[data-request-free]");
    const warning = requestForm.querySelector("[data-request-warning]");
    const names = ["vCPU", "메모리", "디스크"];
    const gib = new Intl.NumberFormat("ko-KR", {minimumFractionDigits: 1, maximumFractionDigits: 10});
    const format = ([cpu, memoryMib, disk]) =>
        `${cpu.toLocaleString("ko-KR")} vCPU · ${gib.format(memoryMib / 1024)} GiB · ${disk.toLocaleString("ko-KR")} GiB`;
    const updateResources = () => {
        const pool = poolPicker.selectedOptions[0]?.dataset;
        if (!pool) return;
        const free = pool.free.split(",").map(Number);
        const capacity = pool.capacity.split(",").map(Number);
        const [cpuStep, memoryStepMib, diskStep] = pool.unit.split(",").map(Number);
        const steps = [cpuStep, memoryStepMib / 1024, diskStep];
        fields.forEach((field, index) => { field.min = field.step = String(steps[index]); });
        const valid = [...fields, participants].every(field => field.validity.valid);
        const total = fields.map(field => field.valueAsNumber * participants.valueAsNumber);
        total[1] *= 1024;
        freeOutput.textContent = format(free);
        totalOutput.textContent = valid ? format(total) : "유효한 인원수와 1인당 자원을 입력하세요.";
        const exceeds = valid ? names.filter((_, index) => total[index] > free[index]) : [];
        const beyondCapacity = valid && total.some((amount, index) => amount > capacity[index]);
        warning.textContent = beyondCapacity ? "자원 풀의 전체 용량을 초과합니다. 인원수나 1인당 자원을 줄이세요."
            : exceeds.length ? `${exceeds.join(", ")} 요청량이 현재 잔여량을 초과합니다. 접수할 때 선택한 기간의 예약을 확인합니다.` : "";
        warning.hidden = warning.textContent === "";
    };
    requestForm.addEventListener("input", updateResources);
    poolPicker.addEventListener("change", updateResources);
    updateResources();
}

const bulkForm = document.querySelector("[data-bulk-assignment]");
if (bulkForm) {
    const all = bulkForm.querySelector("[data-select-all]");
    const recipients = Array.from(bulkForm.querySelectorAll('input[name="students"]'));
    const students = recipients.filter(recipient => !recipient.hasAttribute("data-self-assignment"));
    const count = bulkForm.querySelector("[data-selection-count]");
    const selected = () => recipients.filter(recipient => recipient.checked).length;
    const updateSelection = () => {
        const selectedStudents = students.filter(student => student.checked).length;
        all.checked = students.length > 0 && selectedStudents === students.length;
        all.indeterminate = selectedStudents > 0 && !all.checked;
        count.textContent = `${recipients.length}명 중 ${selected()}명 선택`;
    };
    bulkForm.querySelector("[data-select-all-row]").hidden = students.length === 0;
    count.hidden = false;
    all.addEventListener("change", () => {
        for (const student of students) student.checked = all.checked;
    });
    bulkForm.addEventListener("change", updateSelection);
    bulkForm.addEventListener("submit", event => {
        if (!selected()) {
            event.preventDefault();
            count.textContent = "VM을 배정할 대상을 한 명 이상 선택하세요.";
            recipients[0]?.focus();
        } else if (event.submitter?.hasAttribute("data-provision")
            && !window.confirm(`선택한 ${selected()}명의 VM을 바로 생성할까요? 생성 후 배정된 계정에서 접속할 수 있습니다.`)) {
            event.preventDefault();
        }
    });
    updateSelection();
}

const defaultPanel = document.querySelector("[data-dashboard-default]");
if (defaultPanel) {
    const panels = document.querySelectorAll("[data-dashboard-panel]");
    const links = document.querySelectorAll("[data-view-link]");
    let active = defaultPanel;
    const showPanel = () => {
        const target = document.getElementById(window.location.hash.slice(1));
        if (target?.id !== "main-content") active = target?.closest("[data-dashboard-panel]") || defaultPanel;
        for (const panel of panels) panel.hidden = panel !== active;
        for (const link of links) {
            if (link.hash === "#" + active.id) link.setAttribute("aria-current", "page");
            else link.removeAttribute("aria-current");
        }
        if (target === active) window.scrollTo(0, 0);
        else if (target?.closest("[data-dashboard-panel]")) target.scrollIntoView();
    };
    window.addEventListener("hashchange", showPanel);
    showPanel();
    document.documentElement.classList.add("dashboard-ready");
}

for (const panel of document.querySelectorAll("[data-partial-url]")) {
    const feedback = panel.querySelector("[data-panel-feedback]");
    let displayedQuery = window.location.search;
    let currentRequest;

    async function loadPanel(destination, updateHistory, restoreFocus) {
        currentRequest?.abort();
        const request = new AbortController();
        currentRequest = request;
        const before = window.location.href;
        const endpoint = new URL(panel.dataset.partialUrl, before);
        endpoint.search = destination.search;
        panel.setAttribute("aria-busy", "true");
        feedback.hidden = true;
        try {
            const response = await fetch(endpoint, {
                cache: "no-store", signal: AbortSignal.any([request.signal, AbortSignal.timeout(8000)])
            });
            if (request.signal.aborted || window.location.href !== before) return;
            if (response.redirected) {
                window.location.assign(destination);
                return;
            }
            if (!response.ok) throw new Error("Unable to load the requested list");
            const fragment = new DOMParser().parseFromString(await response.text(), "text/html");
            if (request.signal.aborted || window.location.href !== before) return;
            const next = fragment.querySelector("[data-panel-content]");
            if (!next) throw new Error("Missing list content");
            panel.querySelector("[data-panel-content]").replaceWith(next);
            displayedQuery = destination.search;
            if (updateHistory && destination.href !== before) window.history.pushState(null, "", destination);
            if (restoreFocus) {
                const matchingLink = Array.from(next.querySelectorAll("[data-panel-link]"))
                    .find(link => link.href === destination.href);
                const control = matchingLink || next.querySelector('[aria-current="page"], [data-panel-filter] button');
                if (control) control.focus({ preventScroll: true });
                else {
                    const heading = next.querySelector("h1");
                    heading.tabIndex = -1;
                    heading.focus({ preventScroll: true });
                }
            }
        } catch {
            if (request.signal.aborted || window.location.href !== before) return;
            feedback.textContent = "목록을 불러오지 못했습니다. 잠시 후 다시 시도하세요.";
            feedback.hidden = false;
        } finally {
            if (currentRequest === request) panel.removeAttribute("aria-busy");
        }
    }

    panel.addEventListener("click", event => {
        if (!(event.target instanceof Element)) return;
        const link = event.target.closest("[data-panel-link]");
        if (!link || event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
        event.preventDefault();
        loadPanel(new URL(link.href), true, true);
    });
    panel.addEventListener("submit", event => {
        const form = event.target;
        if (!(form instanceof HTMLFormElement) || !form.matches("[data-panel-filter]")) return;
        event.preventDefault();
        const destination = new URL(form.action);
        destination.search = new URLSearchParams(new FormData(form));
        loadPanel(destination, true, true);
    });
    window.addEventListener("popstate", () => {
        const destination = new URL(window.location.href);
        if (destination.hash === "#" + panel.id && destination.search !== displayedQuery) {
            loadPanel(destination, false, false);
        }
    });
}

const statusFilter = document.querySelector("[data-status-filter]");
if (statusFilter) {
    const rows = document.querySelectorAll("[data-status-list] [data-status]");
    const empty = document.querySelector("[data-filter-empty]");
    const filterLabs = () => {
        let visible = 0;
        for (const row of rows) {
            row.hidden = Boolean(statusFilter.value && row.dataset.status !== statusFilter.value);
            if (!row.hidden) visible++;
        }
        empty.hidden = visible !== 0;
    };
    statusFilter.addEventListener("change", filterLabs);
    for (const link of document.querySelectorAll("[data-filter-link]")) {
        link.addEventListener("click", () => {
            statusFilter.value = link.dataset.filterLink;
            filterLabs();
        });
    }
    filterLabs();
}

const auditPanel = document.getElementById("audit");
if (auditPanel) {
    auditPanel.addEventListener("change", event => {
        const period = event.target;
        if (!period.matches("[data-audit-period]")) return;
        const range = period.form.querySelector("[data-audit-date-range]");
        const custom = period.value === "CUSTOM";
        range.hidden = !custom;
        for (const field of range.querySelectorAll("input")) field.disabled = !custom;
    });
}

const capacityServer = document.querySelector("[data-capacity-server]");
if (capacityServer) {
    const pools = document.querySelectorAll("[data-capacity-pool]");
    const empty = document.querySelector("[data-capacity-empty]");
    const filterPools = () => {
        let hasPool = false;
        for (const pool of pools) {
            pool.hidden = Boolean(capacityServer.value && pool.dataset.capacityPool !== capacityServer.value);
            hasPool ||= !pool.hidden;
        }
        empty.textContent = capacityServer.value ? "이 서버에 등록된 자원 풀이 없습니다." : "등록된 자원 풀이 없습니다.";
        empty.hidden = hasPool;
    };
    capacityServer.addEventListener("change", filterPools);
    filterPools();
}

const rosterCourse = document.querySelector("[data-roster-course]");
rosterCourse?.addEventListener("change", () => rosterCourse.form.requestSubmit());

const rosterFile = document.querySelector("[data-roster-file]");
if (rosterFile) {
    const error = document.getElementById("roster-file-error");
    const maxBytes = Number(rosterFile.dataset.rosterFile);
    const picker = rosterFile.closest("[data-file-picker]");
    const fileName = picker.querySelector("[data-file-name]");
    picker.classList.add("file-picker-enhanced");
    const checkSize = () => {
        fileName.textContent = rosterFile.files[0]?.name || "선택한 파일 없음";
        const tooLarge = (rosterFile.files[0]?.size ?? 0) > maxBytes;
        error.hidden = !tooLarge;
        rosterFile.setAttribute("aria-invalid", String(tooLarge));
        rosterFile.setCustomValidity(tooLarge ? error.textContent : "");
    };
    rosterFile.addEventListener("change", checkSize);
    checkSize();
}

const rosterImportResult = document.getElementById("roster-import-result");
if (rosterImportResult?.hasAttribute("role")) {
    rosterImportResult.focus({preventScroll: true});
    rosterImportResult.scrollIntoView({block: "nearest"});
}

function stableMarkup(panel) {
    const copy = panel.cloneNode(true);
    // CSRF tokens and countdowns can change without a change in assignment state.
    for (const field of copy.querySelectorAll("input[name=_csrf]")) field.removeAttribute("value");
    for (const countdown of copy.querySelectorAll("[data-ends-epoch]")) countdown.textContent = "";
    return copy.innerHTML;
}

for (const region of document.querySelectorAll("[data-live-url]")) {
    let panel = region.querySelector("[data-live-content]");
    let markup = stableMarkup(panel);
    const feedback = region.querySelector("[data-live-feedback]");
    const interval = panel.classList.contains("batch-progress") ? 5000 : 30000;
    let refreshing = false;
    let stopped = false;
    let timer;

    function schedule(delay = interval) {
        clearTimeout(timer);
        if (!stopped && !document.hidden) timer = setTimeout(refresh, delay);
    }

    async function refresh() {
        if (refreshing || stopped || document.hidden) return;
        if (region.closest("[hidden]") || panel.contains(document.activeElement)) {
            schedule();
            return;
        }
        refreshing = true;
        try {
            const response = await fetch(region.dataset.liveUrl, {cache: "no-store", signal: AbortSignal.timeout(8000)});
            if (response.redirected) {
                stopped = true;
                feedback.hidden = false;
                feedback.textContent = "로그인 세션이 만료됐습니다. 다시 로그인하면 최신 상태를 볼 수 있습니다.";
                return;
            }
            if (!response.ok) throw new Error("Unable to refresh status");
            const next = new DOMParser().parseFromString(await response.text(), "text/html").querySelector("[data-live-content]");
            if (!next) throw new Error("Missing status panel");
            if (document.hidden || region.closest("[hidden]") || panel.contains(document.activeElement)) return;
            const nextMarkup = stableMarkup(next);
            if (nextMarkup !== markup) {
                panel.replaceWith(next);
                panel = next;
                markup = nextMarkup;
            }
            feedback.hidden = true;
            feedback.textContent = "";
        } catch {
            feedback.hidden = false;
            feedback.textContent = "최신 상태를 불러오지 못했습니다. 잠시 후 다시 확인합니다.";
        } finally {
            refreshing = false;
            schedule();
        }
    }

    document.addEventListener("visibilitychange", () => schedule(0));
    window.addEventListener("hashchange", () => schedule(0));
    schedule();
}

const assignmentSection = document.querySelector("[data-status-url]");
if (assignmentSection) {
    const controls = assignmentSection.querySelector("[data-assignment-controls]");
    const refresh = controls.querySelector("[data-assignment-refresh]");
    const login = controls.querySelector("[data-assignment-login]");
    const feedback = assignmentSection.querySelector("[data-assignment-feedback]");
    let list = assignmentSection.querySelector("[data-assignment-list]");
    let refreshing = false;
    let sessionExpired = false;
    let timer;

    assignmentSection.addEventListener("click", event => {
        if (!(event.target instanceof Element)) return;
        const trigger = event.target.closest("[data-open-reset]");
        if (trigger) document.getElementById(trigger.dataset.openReset)?.showModal();
    });
    assignmentSection.addEventListener("close", () => updateAssignments(), true);

    let content = stableMarkup(list);

    function schedule() {
        clearTimeout(timer);
        const pending = list.querySelector('[data-state="PROVISIONING"], [data-state="RELEASING"], [data-power-pending]');
        if (!document.hidden && !sessionExpired) timer = setTimeout(updateAssignments, pending ? 4000 : 15000);
    }

    async function updateAssignments(manual = false) {
        if (refreshing || sessionExpired || document.hidden || list.querySelector("dialog[open]")) return;
        refreshing = true;
        if (manual) feedback.textContent = "상태를 확인하는 중입니다.";
        try {
            const response = await fetch(assignmentSection.dataset.statusUrl, {
                cache: "no-store", signal: AbortSignal.timeout(8000)
            });
            if (list.querySelector("dialog[open]")) return;
            if (response.redirected && new URL(response.url).pathname === new URL(login.href).pathname) {
                sessionExpired = true;
                const restoreFocus = document.activeElement === refresh;
                refresh.hidden = true;
                login.hidden = false;
                if (restoreFocus) login.focus({preventScroll: true});
                feedback.textContent = "로그인 세션이 만료됐습니다. 다시 로그인해 배정 상태를 확인하세요.";
                return;
            }
            if (!response.ok) throw new Error("Unable to load assignment status");
            const page = new DOMParser().parseFromString(await response.text(), "text/html");
            if (list.querySelector("dialog[open]")) return;
            const next = page.querySelector("[data-assignment-list]");
            if (!next) throw new Error("Missing assignment status");
            const nextContent = stableMarkup(next);
            const changed = nextContent !== content;
            const currentReady = new Set(Array.from(list.querySelectorAll("[data-vm-ready]"), item => item.dataset.vmReady));
            const newReady = Array.from(next.querySelectorAll("[data-vm-ready]")).some(item => !currentReady.has(item.dataset.vmReady));
            if (changed) {
                const disclosures = new Map(Array.from(list.querySelectorAll("[data-disclosure]"),
                    disclosure => [disclosure.dataset.disclosure, disclosure.open]));
                for (const disclosure of next.querySelectorAll("[data-disclosure]")) {
                    if (disclosures.has(disclosure.dataset.disclosure)) {
                        disclosure.open = disclosures.get(disclosure.dataset.disclosure);
                    }
                }
                const restoreFocus = list.contains(document.activeElement);
                list.replaceWith(next);
                list = next;
                content = nextContent;
                updateCountdowns();
                if (restoreFocus) assignmentSection.querySelector("h1").focus({preventScroll: true});
            }
            feedback.textContent = newReady ? "새로 준비된 VM에 접속할 수 있습니다."
                : changed || manual ? "최신 배정 상태를 확인했습니다." : "";
        } catch {
            feedback.textContent = "상태를 가져오지 못했습니다. 잠시 기다리거나 상태 새로고침을 눌러 주세요.";
        } finally {
            refreshing = false;
            schedule();
        }
    }

    controls.hidden = false;
    function updateCountdowns() {
        for (const countdown of list.querySelectorAll("[data-ends-epoch]")) {
            const remaining = Number(countdown.dataset.endsEpoch) * 1000 - Date.now();
            const minutes = Math.ceil(remaining / 60000);
            const days = Math.floor(minutes / 1440);
            const hours = Math.floor(minutes % 1440 / 60);
            countdown.textContent = remaining <= 0 ? "실습 시간 종료"
                : remaining < 60000 ? "1분 미만"
                : [days > 0 ? `${days}일` : "", hours > 0 ? `${hours}시간` : "", `${minutes % 60}분`].filter(Boolean).join(" ");
        }
    }
    updateCountdowns();
    setInterval(updateCountdowns, 5000);
    refresh.addEventListener("click", () => updateAssignments(true));
    document.addEventListener("visibilitychange", () => {
        if (document.hidden) clearTimeout(timer);
        else updateAssignments();
    });
    schedule();
}

document.addEventListener("click", async event => {
    if (!(event.target instanceof Element)) return;
    const button = event.target.closest("[data-copy]");
    if (!button) return;
    const source = document.getElementById(button.dataset.copy);
    if (!source) return;
    try {
        await navigator.clipboard.writeText(source.textContent);
        button.textContent = "복사됨";
    } catch {
        const range = document.createRange();
        range.selectNodeContents(source);
        const selection = window.getSelection();
        selection.removeAllRanges();
        selection.addRange(range);
        button.textContent = "선택한 명령을 Ctrl+C로 복사";
    }
});
