// What an agent can see and do in a page. The app calls this function in the page
// with one step, and gets back a description or an error.
(function (step) {
    "use strict";

    const KEY = "__laceElements";
    const MAX_TEXT = 20000;
    const MAX_ELEMENTS = 100;
    const MAX_NAME = 80;
    const USABLE = [
        "a[href]", "button", "input:not([type=hidden])", "select", "textarea", "summary", "label",
        "[role=button]", "[role=link]", "[role=checkbox]", "[role=radio]", "[role=switch]", "[role=tab]",
        "[role=menuitem]", "[role=option]", "[onclick]", "[contenteditable='']", "[contenteditable=true]",
        "[tabindex]:not([tabindex^='-'])",
    ].join(",");

    const short = (text) => String(text || "").replace(/\s+/g, " ").trim().slice(0, MAX_NAME);

    function isShown(element) {
        const box = element.getBoundingClientRect();
        return box.width > 0 && box.height > 0 && getComputedStyle(element).visibility !== "hidden";
    }

    function isOnScreen(element) {
        const box = element.getBoundingClientRect();
        return box.bottom > 0 && box.top < innerHeight;
    }

    /** A label counts only when it stands for a control that is hidden. */
    function isUsable(element) {
        if (!isShown(element)) return false;
        return element.localName !== "label" || (element.control !== null && !isShown(element.control));
    }

    function isField(element) {
        if (element.localName === "textarea") return true;
        const buttons = ["button", "submit", "reset", "image", "checkbox", "radio", "file"];
        return element.localName === "input" && !buttons.includes(element.type);
    }

    function kindOf(element) {
        const role = element.getAttribute("role");
        if (role) return short(role);
        if (isField(element) || element.isContentEditable) return "field";
        switch (element.localName) {
            case "a": return "link";
            case "select": return "choice";
            case "input": return ["checkbox", "radio", "file"].includes(element.type) ? element.type : "button";
            default: return element.localName;
        }
    }

    function nameOf(element) {
        const label = element.labels && element.labels[0];
        const image = element.querySelector("img[alt]");
        const isButton = element.localName === "input" && !isField(element);
        // The text of a list would be all of its options.
        const own = element.localName === "select" || element.localName === "textarea" ? "" : element.innerText;
        return short(element.getAttribute("aria-label")) || short(label && label.innerText) ||
            short(element.placeholder) || short(own) || short(isButton && element.value) ||
            short(element.title) || short(image && image.alt) || short(element.name) || short(element.id);
    }

    function describe(element) {
        let text = `${kindOf(element)} "${nameOf(element)}"`;
        if (element.type === "password") {
            if (element.value) text += " (filled)";
        } else if (isField(element) && element.value) {
            text += ` with "${short(element.value)}"`;
        }
        if (element.localName === "select") {
            const options = Array.from(element.options, (option) => short(option.text));
            const chosen = element.selectedOptions[0];
            text += ` with "${short(chosen && chosen.text)}", one of: ${options.slice(0, 20).join(", ")}`;
        }
        if (element.checked || element.getAttribute("aria-checked") === "true") text += " (checked)";
        if (isDisabled(element)) text += " (disabled)";
        return text;
    }

    function isDisabled(element) {
        return element.matches(":disabled") || element.getAttribute("aria-disabled") === "true";
    }

    function read() {
        let elements = Array.from(document.querySelectorAll(USABLE)).filter(isUsable);
        if (elements.length > MAX_ELEMENTS) {
            // What can be seen now matters most.
            const near = elements.filter(isOnScreen);
            elements = near.concat(elements.filter((element) => !isOnScreen(element))).slice(0, MAX_ELEMENTS);
        }
        Object.defineProperty(document, KEY, { value: elements, configurable: true });
        const text = (document.body ? document.body.innerText : "").replace(/\n{3,}/g, "\n\n");
        return {
            title: document.title,
            text: text.slice(0, MAX_TEXT),
            isCut: text.length > MAX_TEXT,
            elements: elements.map(describe),
        };
    }

    function find(number) {
        const elements = document[KEY];
        if (!elements) throw new Error("The page has changed. Read it again.");
        const element = elements[number - 1];
        if (!element || !element.isConnected) throw new Error("The element is gone. Read the page again.");
        if (isDisabled(element)) throw new Error("The element is disabled.");
        element.scrollIntoView({ block: "center", inline: "nearest", behavior: "instant" });
        return element;
    }

    /** Many menus listen to the finger instead of the click. */
    function click(element) {
        const box = element.getBoundingClientRect();
        const at = {
            bubbles: true, cancelable: true, composed: true, view: window, button: 0,
            clientX: box.left + box.width / 2, clientY: box.top + box.height / 2,
        };
        const pointer = { ...at, pointerId: 1, pointerType: "touch", isPrimary: true };
        element.dispatchEvent(new PointerEvent("pointerdown", pointer));
        element.dispatchEvent(new MouseEvent("mousedown", at));
        if (element.focus) element.focus({ preventScroll: true });
        element.dispatchEvent(new PointerEvent("pointerup", pointer));
        element.dispatchEvent(new MouseEvent("mouseup", at));
        if (element.click) element.click();
        else element.dispatchEvent(new MouseEvent("click", at));
    }

    function choose(element, text) {
        const wanted = short(text);
        const option = Array.from(element.options).find((it) => short(it.text) === wanted || it.value === text);
        if (!option) throw new Error(`There is no choice "${wanted}".`);
        option.selected = true;
    }

    /** Frameworks replace `value`, and learn of a change only through the original. */
    function fill(element, text) {
        const owner = element.localName === "textarea" ? HTMLTextAreaElement : HTMLInputElement;
        Object.getOwnPropertyDescriptor(owner.prototype, "value").set.call(element, text);
    }

    function pressEnter(element) {
        const key = { key: "Enter", code: "Enter", keyCode: 13, which: 13, bubbles: true, cancelable: true };
        let goesOn = element.dispatchEvent(new KeyboardEvent("keydown", key));
        goesOn = goesOn && element.dispatchEvent(new KeyboardEvent("keypress", key));
        if (goesOn && element.form) element.form.requestSubmit();
        element.dispatchEvent(new KeyboardEvent("keyup", key));
    }

    function type(element, text) {
        const hasEnter = element.localName === "input" && /\n$/.test(text);
        if (element.focus) element.focus({ preventScroll: true });
        if (element.localName === "select") choose(element, text);
        else if (isField(element)) fill(element, hasEnter ? text.replace(/\r?\n$/, "") : text);
        else if (element.isContentEditable) element.textContent = text;
        else throw new Error("The element takes no text. Click it instead.");
        element.dispatchEvent(new InputEvent("input", { bubbles: true, inputType: "insertText", data: text }));
        element.dispatchEvent(new Event("change", { bubbles: true }));
        if (hasEnter) pressEnter(element);
    }

    /** Moves what is in the middle of the screen, because many pages scroll only a part. */
    function scroll(direction) {
        const sign = direction === "up" ? -1 : 1;
        let element = document.elementFromPoint(innerWidth / 2, innerHeight / 2);
        while (element && element !== document.body && element !== document.documentElement) {
            const overflow = getComputedStyle(element).overflowY;
            if (element.scrollHeight > element.clientHeight && /auto|scroll/.test(overflow)) {
                element.scrollBy({ top: sign * element.clientHeight * 0.9, behavior: "instant" });
                return;
            }
            element = element.parentElement;
        }
        scrollBy({ top: sign * innerHeight * 0.9, behavior: "instant" });
    }

    try {
        switch (step.action) {
            case "click": click(find(step.element)); return {};
            case "type": type(find(step.element), step.text); return {};
            case "scroll": scroll(step.direction); return {};
            default: return read();
        }
    } catch (error) {
        return { error: String(error.message || error) };
    }
})
