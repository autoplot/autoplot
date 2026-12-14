/* Keep constraint feedback inside the existing input control. */
function initializeConstraints(field, defaultValue) {
    const d = field.dataset;
    if (d.min === undefined && d.max === undefined && d.regex === undefined) {
        return;
    }
    const min = d.min === undefined ? -Infinity : Number(d.min);
    const max = d.max === undefined ? Infinity : Number(d.max);
    let regex = null;
    if (d.regex !== undefined) {
        try {
            regex = new RegExp('^(?:' + d.regex + ')$');
        } catch (exception) {
            // Java-only regex syntax cannot reliably be checked in the browser.
            console.warn('Unsupported browser regex for ' + field.name);
        }
    }
    function number(value) {
        return /^[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?$/.test(value.trim())
            ? Number(value) : NaN;
    }
    function valid(value) {
        const n = number(value);
        return (!d.numeric || (Number.isFinite(n) && n >= min && n <= max
            && (!d.integer || Number.isInteger(n))))
            && (!regex || regex.test(value));
    }
    let lastValid = valid(field.value) ? field.value : defaultValue;
    function feedback() {
        const ok = valid(field.value);
        if (ok) lastValid = field.value;
        field.classList.toggle('constraint-warning', !ok);
        field.setAttribute('aria-invalid', String(!ok));
    }
    function constrain() {
        if (!valid(field.value)) {
            const n = number(field.value);
            if (d.numeric && Number.isFinite(n) && (n < min || n > max)) {
                const bounded = String(Math.max(min, Math.min(max, n)));
                field.value = valid(bounded) ? bounded : lastValid;
            } else {
                field.value = lastValid;
            }
        }
        feedback();
    }
    field.addEventListener('input', feedback);
    field.addEventListener('blur', constrain);
    field.form.addEventListener('submit', constrain);
    field.form.addEventListener('formdata', event => {
        constrain();
        event.formData.set(field.name, field.value);
    });
    feedback();
}

/* Parameter controls are independent of script execution and progress polling. */
function initializeParameterEditor(row) {
    const field = row.querySelector('.param-value');
    const checkbox = row.querySelector('.param-checkbox');
    const calendar = row.querySelector('.range-calendar');
    const error = row.querySelector('.param-error');
    const historyKey = 'autoplot.timerange.history';

    initializeConstraints(field, row.dataset.default);

    if (checkbox) {
        // The named hidden input is the only submitted checkbox value.
        function synchronizeCheckbox() {
            field.value = checkbox.checked ? checkbox.dataset.true : checkbox.dataset.false;
        }

        checkbox.addEventListener('change', synchronizeCheckbox);

        // Read the actual checkbox state when the browser constructs the request.
        // This also covers programmatic changes that do not fire a change event.
        field.form.addEventListener('formdata', event => {
            synchronizeCheckbox();
            event.formData.set(field.name, field.value);
        });
    }

    function readHistory() {
        try {
            return JSON.parse(localStorage.getItem(historyKey) || '[]');
        } catch (exception) {
            return [];
        }
    }

    function rememberRange() {
        if (!calendar || !field.value.trim()) {
            return;
        }
        const recent = [field.value, ...readHistory().filter(value => value !== field.value)].slice(0, 15);
        try {
            localStorage.setItem(historyKey, JSON.stringify(recent));
        } catch (exception) {
            // Storage can be disabled; the editor still works.
        }
    }

    if (calendar) {
        for (const value of readHistory()) {
            const option = document.createElement('option');
            option.value = value;
            field.list.appendChild(option);
        }
        field.form.addEventListener('submit', rememberRange);
        calendar.addEventListener('change', () => {
            if (calendar.value) {
                field.value = calendar.value;
                rememberRange();
            }
            calendar.hidden = true;
        });
    }

    row.addEventListener('click', async event => {
        const button = event.target.closest('button[data-action]');
        if (!button) {
            return;
        }
        const action = button.dataset.action;
        error.textContent = '';
        if (action === 'reset') {
            const value = row.dataset.default;
            if (checkbox) {
                checkbox.checked = value === checkbox.dataset.true;
                field.value = checkbox.checked ? checkbox.dataset.true : checkbox.dataset.false;
            } else {
                field.value = value;
                field.dispatchEvent(new Event('input'));
            }
        } else if (action === 'calendar') {
            calendar.hidden = !calendar.hidden;
            if (!calendar.hidden) {
                calendar.value = /^\d{4}-\d{2}-\d{2}$/.test(field.value) ? field.value : '';
                if (calendar.showPicker) {
                    calendar.showPicker();
                }
            }
        } else {
            const original = field.value;
            const url = new URL('ScriptGUIServlet', location.href);
            url.searchParams.set('rangeAction', action);
            url.searchParams.set('range', original);
            button.disabled = true;
            try {
                const response = await fetch(url, {cache: 'no-store'});
                if (!response.ok) {
                    throw new Error('Cannot navigate this time range.');
                }
                const value = await response.text();
                if (field.value === original) {
                    field.value = value;
                    rememberRange();
                }
            } catch (exception) {
                error.textContent = exception.message;
            } finally {
                button.disabled = false;
            }
        }
    });
}

document.addEventListener('DOMContentLoaded', () => {
    document.querySelectorAll('.script-param').forEach(initializeParameterEditor);
});
