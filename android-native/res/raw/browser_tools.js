function (operation, args, stateKey) {
    const fail = message => { throw new Error(message); };
    const compact = (value, limit = 160) => String(value ?? '').replace(/\s+/g, ' ').trim().slice(0, limit);
    const visible = element => {
        const style = getComputedStyle(element);
        return element.isConnected && element.getClientRects().length > 0 &&
            style.visibility === 'visible' && style.display !== 'none';
    };
    const editable = element => element.isContentEditable ||
        element.matches('textarea,input:not([type=hidden]):not([type=file]):not([type=checkbox]):not([type=radio]):not([type=submit]):not([type=button])');
    const selector = 'a[href],button,input,textarea,select,summary,[role=button],[role=link],[role=checkbox],[role=switch],[role=tab],[contenteditable=true],iframe,[tabindex]';
    function resolve(required) {
        if (!args.ref && !required) return null;
        const observation = window[stateKey];
        const index = /^@e([1-9]\d*)$/.exec(args.ref || '');
        if (!observation || observation.scope !== args.scope || !index) fail('Observe the page again to obtain a current ref and scope.');
        const element = observation.elements[Number(index[1]) - 1];
        if (!element || !element.isConnected) fail('This element was replaced. Observe the page again.');
        return element;
    }
    const signal = (element, name) => element.dispatchEvent(new Event(name, {bubbles: true}));
    function key(element, chord) {
        const parts = chord.split('+');
        const key = parts.pop();
        if (!key) fail('Invalid key chord.');
        const mods = new Set(parts.map(value => value.toLowerCase()));
        const options = {key, bubbles: true, cancelable: true, ctrlKey: mods.has('control'),
            shiftKey: mods.has('shift'), altKey: mods.has('alt'), metaKey: mods.has('meta')};
        const allowDefault = element.dispatchEvent(new KeyboardEvent('keydown', options));
        if (allowDefault && key === 'Enter' && element.form && !element.matches('textarea')) {
            element.form.requestSubmit();
        }
        element.dispatchEvent(new KeyboardEvent('keyup', options));
    }
    try {
        let element;
        switch (operation) {
        case 'observe': {
            const elements = [];
            for (const candidate of document.querySelectorAll(selector)) {
                if (visible(candidate)) elements.push(candidate);
                if (elements.length === 75) break;
            }
            const scope = typeof crypto.randomUUID === 'function' ? crypto.randomUUID() : String(Date.now()) + Math.random();
            window[stateKey] = {scope, elements};
            return {scope, text: (document.body?.innerText || '').slice(0, 12000), elements: elements.map((item, index) => ({
                ref: '@e' + (index + 1), tag: item.localName, role: item.getAttribute('role'),
                label: compact(item.getAttribute('aria-label') || item.labels?.[0]?.innerText ||
                    item.innerText || item.getAttribute('placeholder') || item.getAttribute('title') || item.name),
                disabled: Boolean(item.disabled || item.getAttribute('aria-disabled') === 'true')
            }))};
        }
        case 'capture_challenge': {
            element = resolve(true);
            if (!visible(element)) fail('The widget is not visible.');
            const rect = element.getBoundingClientRect();
            const x = Math.max(0, rect.left), y = Math.max(0, rect.top);
            const width = Math.min(innerWidth, rect.right) - x;
            const height = Math.min(innerHeight, rect.bottom) - y;
            if (width <= 0 || height <= 0) fail('Scroll the widget into view before capture.');
            return {region: {x, y, width, height}, viewport: {width: innerWidth, height: innerHeight,
                device_pixel_ratio: devicePixelRatio, scroll_x: scrollX, scroll_y: scrollY}};
        }
        case 'info':
            return {title: document.title, url: location.href, viewport: {width: innerWidth, height: innerHeight,
                device_pixel_ratio: devicePixelRatio, scroll_x: scrollX, scroll_y: scrollY}};
        case 'read':
            element = resolve(false);
            if (element?.matches('input[type=password]')) fail('Password fields cannot be read.');
            if (args.read === 'text') return {value: (element?.innerText ?? document.body?.innerText ?? '').slice(0, 12000)};
            if (args.read === 'html') return {value: (element || document.documentElement).outerHTML.slice(0, 12000)};
            if (!element) fail('This read operation requires an element ref.');
            if (args.read === 'value') return {value: compact(element.value, 12000)};
            if (args.read === 'checked') return {value: Boolean(element.checked || element.getAttribute('aria-checked') === 'true')};
            if (args.read === 'attribute') return {value: compact(element.getAttribute(args.attribute), 12000)};
            fail('Invalid read operation.');
            break;
        case 'wait':
            element = resolve(false);
            if (typeof args.text === 'string') return {ready: (document.body?.innerText || '').includes(args.text) !== Boolean(args.absent)};
            if (!element) fail('Waiting for an element requires a ref and scope.');
            switch (args.state) {
            case 'visible': return {ready: visible(element)};
            case 'hidden': return {ready: !visible(element)};
            case 'enabled': return {ready: !element.disabled};
            case 'disabled': return {ready: Boolean(element.disabled)};
            case 'checked': return {ready: Boolean(element.checked)};
            case 'unchecked': return {ready: !element.checked};
            case 'value': return {ready: element.value === args.value};
            default: fail('Invalid element state.');
            }
            break;
        case 'scroll':
            element = resolve(false);
            if (!args.direction && !args.edge && element) element.scrollIntoView({block: 'center'});
            else if (args.edge === 'top' || args.edge === 'bottom') window.scrollTo(0, args.edge === 'top' ? 0 : document.documentElement.scrollHeight);
            else {
                const distance = Math.min(10000, Math.max(1, Number(args.pixels) || 600));
                const delta = {up: [0, -distance], down: [0, distance], left: [-distance, 0], right: [distance, 0]}[args.direction];
                if (!delta) fail('Specify a direction, edge or element ref.');
                (element || window).scrollBy(...delta);
            }
            return {};
        case 'press':
            element = resolve(false) || document.activeElement || document.body;
            for (const chord of String(args.keys).trim().split(/\s+/).slice(0, 12)) key(element, chord);
            return {};
        default:
            element = resolve(true);
            if (!visible(element) || element.disabled || element.getAttribute('aria-disabled') === 'true') fail('The element is hidden or disabled.');
            if (operation === 'click') {
                element.scrollIntoView({block: 'center'});
                element.click();
            } else if (operation === 'hover') {
                element.dispatchEvent(new MouseEvent('mouseover', {bubbles: true}));
                element.dispatchEvent(new MouseEvent('mousemove', {bubbles: true}));
            } else if (operation === 'focus') {
                element.focus();
            } else if (operation === 'fill') {
                if (!editable(element) || element.readOnly || typeof args.text !== 'string') fail('Choose an editable element.');
                element.focus();
                if (element.isContentEditable) {
                    element.textContent = (args.append ? element.textContent : '') + args.text;
                } else {
                    const prototype = element.matches('textarea') ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
                    Object.getOwnPropertyDescriptor(prototype, 'value').set.call(element, (args.append ? element.value : '') + args.text);
                }
                signal(element, 'input');
                signal(element, 'change');
                if (args.submit) key(element, 'Enter');
            } else if (operation === 'select') {
                if (!element.matches('select') || !Array.from(element.options).some(option => option.value === args.value && !option.disabled)) fail('That option is unavailable.');
                element.value = args.value;
                signal(element, 'input');
                signal(element, 'change');
            } else if (operation === 'check') {
                if (!element.matches('input[type=checkbox],[role=checkbox],[role=switch]') || typeof args.checked !== 'boolean') fail('Choose a checkbox or switch.');
                if (Boolean(element.checked || element.getAttribute('aria-checked') === 'true') !== args.checked) element.click();
            } else fail('Unknown browser operation.');
            return {};
        }
    } catch (error) {
        return {error: String(error.message || error).slice(0, 500)};
    }
}
