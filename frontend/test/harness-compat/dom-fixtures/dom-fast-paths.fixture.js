// Checks that the harness's jsdom fast paths match jest's jsdom environment on
// label-control lookup, computed styles, deferred Mantine style sheets and
// selector matching.

afterEach(() => {
  document.head.innerHTML = "";
  document.body.innerHTML = "";
});

test("resolves label.control and input.labels for wrapping, for-id, duplicate ids and non-labelable targets", () => {
  document.body.innerHTML = `
    <label id="l1" for="field-a">First</label>
    <input id="field-a" type="text" />
    <input id="field-a" type="text" data-dup="true" />
    <label id="l2"><input id="wrapped" type="checkbox" /></label>
    <label id="l3" for="not-labelable">Div</label>
    <div id="not-labelable"></div>
    <label id="l4" for="hidden-input">Hidden</label>
    <input id="hidden-input" type="hidden" />
  `;

  const [firstA, secondA] = document.querySelectorAll("#field-a");
  const wrapped = document.getElementById("wrapped");
  const l1 = document.getElementById("l1");
  const l2 = document.getElementById("l2");
  const l3 = document.getElementById("l3");
  const l4 = document.getElementById("l4");

  expect(l1.control).toBe(firstA);
  expect(Array.from(firstA.labels)).toEqual([l1]);
  expect(Array.from(secondA.labels)).toEqual([]);
  expect(l2.control).toBe(wrapped);
  expect(Array.from(wrapped.labels)).toEqual([l2]);
  expect(l3.control).toBeNull();
  expect(l4.control).toBeNull();
});

test("matches jsdom computed style defaults, inheritance, inline overrides and stylesheet rules", () => {
  document.body.innerHTML = `
    <div id="block"></div>
    <span id="inline"></span>
    <ul><li id="item"></li></ul>
    <input id="hidden-in" type="hidden" />
    <button id="btn">Click</button>
    <dialog id="closed-dlg"></dialog>
    <dialog id="open-dlg" open></dialog>
    <div id="attr-hidden" hidden></div>
    <ruby><rt id="rt"></rt><rp id="rp"></rp></ruby>
    <div id="parent" style="visibility: hidden; pointer-events: none">
      <span id="child"></span>
      <span id="unset-child" style="visibility: unset"></span>
    </div>
  `;

  expect(getComputedStyle(document.documentElement).display).toBe("");
  expect(getComputedStyle(document.getElementById("block")).display).toBe(
    "block",
  );
  expect(getComputedStyle(document.getElementById("inline")).display).toBe("");
  expect(getComputedStyle(document.getElementById("item")).display).toBe(
    "list-item",
  );
  expect(getComputedStyle(document.getElementById("hidden-in")).display).toBe(
    "none",
  );
  expect(getComputedStyle(document.getElementById("btn")).display).toBe(
    "inline-block",
  );
  expect(getComputedStyle(document.getElementById("btn")).borderTopWidth).toBe(
    "2px",
  );
  expect(getComputedStyle(document.getElementById("closed-dlg")).display).toBe(
    "none",
  );
  expect(getComputedStyle(document.getElementById("open-dlg")).display).toBe(
    "",
  );
  expect(getComputedStyle(document.getElementById("open-dlg")).position).toBe(
    "absolute",
  );
  expect(getComputedStyle(document.getElementById("attr-hidden")).display).toBe(
    "none",
  );
  expect(getComputedStyle(document.getElementById("rt")).display).toBe("block");
  expect(getComputedStyle(document.getElementById("rp")).display).toBe("none");
  expect(getComputedStyle(document.body).marginLeft).toBe("8px");
  expect(getComputedStyle(document.getElementById("block")).width).toBe("");
  expect(getComputedStyle(document.getElementById("block")).translate).toBe("");
  expect(
    getComputedStyle(document.getElementById("block")).backdropFilter,
  ).toBeUndefined();
  expect(
    getComputedStyle(document.getElementById("block")).getPropertyValue(
      "backdrop-filter",
    ),
  ).toBe("");

  const childStyle = getComputedStyle(document.getElementById("child"));
  expect(childStyle.visibility).toBe("hidden");
  expect(childStyle.pointerEvents).toBe("none");
  expect(childStyle.getPropertyValue("pointer-events")).toBe("none");
  expect(childStyle.getPropertyValue("pointerEvents")).toBe("");

  const unsetStyle = getComputedStyle(document.getElementById("unset-child"));
  expect(unsetStyle.visibility).toBe("hidden");

  const style = document.createElement("style");
  style.textContent = `
    .flex-box { display: flex; }
    .force-hidden { display: none !important; }
    input:disabled { display: none; }
    button:disabled { opacity: 0.5; }
    input:enabled { opacity: 0.9; }
    @media (min-width: 40em) { .media-ignored { display: none; } }
    @media screen { .media-screen { display: inline; } }
  `;
  document.head.appendChild(style);

  const box = document.createElement("div");
  box.className = "flex-box media-ignored";
  document.body.appendChild(box);
  const boxStyle = getComputedStyle(box);
  expect(boxStyle instanceof CSSStyleDeclaration).toBe(true);
  expect(boxStyle.display).toBe("flex");
  expect(typeof boxStyle.toString).toBe("function");
  expect(typeof boxStyle.hasOwnProperty).toBe("function");
  expect(String(boxStyle)).toBe("[object Object]");
  expect(Object.keys(boxStyle).length).toBeGreaterThan(0);
  expect(Object.entries(boxStyle).length).toBeGreaterThan(0);
  expect(Object.keys({ ...boxStyle }).length).toBeGreaterThan(0);

  const disabledInput = document.createElement("input");
  disabledInput.disabled = true;
  const enabledInput = document.createElement("input");
  const disabledButton = document.createElement("button");
  disabledButton.disabled = true;
  document.body.append(disabledInput, enabledInput, disabledButton);
  expect(getComputedStyle(disabledInput).display).toBe("none");
  expect(getComputedStyle(enabledInput).opacity).toBe("0.9");
  expect(getComputedStyle(disabledButton).opacity).toBe("0.5");

  box.className = "force-hidden";
  expect(getComputedStyle(box).display).toBe("none");
  expect(getComputedStyle(box).getPropertyPriority("display")).toBe(
    "important",
  );

  box.style.display = "block";
  expect(getComputedStyle(box).display).toBe("block");
  expect(getComputedStyle(box).getPropertyPriority("display")).toBe("");

  box.className = "media-screen";
  box.style.display = "";
  expect(getComputedStyle(box).display).toBe("inline");

  expect(() => getComputedStyle(null)).toThrow(TypeError);
});

test("flushes a deferred Mantine style element when style.sheet is inspected", () => {
  const varsStyle = document.createElement("style");
  varsStyle.setAttribute("data-mantine-styles", "true");
  varsStyle.textContent = ":root { --mantine-color-brand: #509ee3; }";
  document.head.appendChild(varsStyle);

  expect(varsStyle.sheet.cssRules.length).toBe(1);

  // Rules inserted after a flush must still affect computed styles.
  const target = document.createElement("div");
  target.className = "inserted-rule";
  document.body.appendChild(target);
  varsStyle.sheet.insertRule(".inserted-rule { display: none; }", 1);
  expect(getComputedStyle(target).display).toBe("none");
});

test("flushes deferred Mantine style elements when document.styleSheets is inspected", () => {
  const varsStyle = document.createElement("style");
  varsStyle.setAttribute("data-mantine-styles", "true");
  varsStyle.textContent = ":root { --mantine-color-brand: #509ee3; }";
  document.head.appendChild(varsStyle);

  const classesStyle = document.createElement("style");
  classesStyle.setAttribute("data-mantine-styles", "classes");
  classesStyle.textContent =
    "@media (max-width: 48em) { .mantine-visible-from-sm { display: none !important; } }";
  document.head.appendChild(classesStyle);

  expect(document.styleSheets.length).toBe(2);
  expect(document.styleSheets[0].cssRules.length).toBe(1);
});

test("flushes a deferred Mantine style element when getComputedStyle reads a custom property", () => {
  document.documentElement.setAttribute("data-mantine-color-scheme", "light");
  const varsStyle = document.createElement("style");
  varsStyle.setAttribute("data-mantine-styles", "true");
  varsStyle.textContent =
    ':root, :host { --mantine-color-brand: #509ee3; } :root[data-mantine-color-scheme="light"], :host([data-mantine-color-scheme="light"]) { --mantine-color-text: #000; }';
  document.head.appendChild(varsStyle);

  const rootStyle = getComputedStyle(document.documentElement);
  expect(rootStyle.getPropertyValue("--mantine-color-brand").trim()).toBe(
    "#509ee3",
  );
  expect(rootStyle.getPropertyValue("--mantine-color-text").trim()).toBe(
    "#000",
  );
  document.documentElement.removeAttribute("data-mantine-color-scheme");
});

test("keeps throwing SyntaxError for repeated invalid Element.matches selectors", () => {
  const el = document.createElement("div");
  document.body.appendChild(el);
  const captureErrorName = () => {
    try {
      el.matches("div:unknown-pseudo");
      return null;
    } catch (error) {
      return error.name;
    }
  };
  expect(captureErrorName()).toBe("SyntaxError");
  expect(captureErrorName()).toBe("SyntaxError");
  expect(el.matches("div")).toBe(true);
});

test("matches jsdom document.querySelector #id lookup, duplicates, shadow roots and invalid ids", () => {
  document.body.innerHTML = `
    <div id="portal-target" data-order="1" class="match"></div>
    <div id="portal-target" data-order="2"></div>
    <div id="host"></div>
  `;
  const host = document.getElementById("host");
  const shadow = host.attachShadow({ mode: "open" });
  const shadowEl = document.createElement("div");
  shadowEl.id = "shadow-only";
  shadow.appendChild(shadowEl);

  expect(
    document.querySelector("#portal-target")?.getAttribute("data-order"),
  ).toBe("1");
  expect(
    document.querySelector("  #portal-target  ")?.getAttribute("data-order"),
  ).toBe("1");
  expect(
    document.querySelector("#portal-target.match")?.getAttribute("data-order"),
  ).toBe("1");
  expect(document.querySelector("#missing")).toBeNull();
  expect(document.querySelector("#shadow-only")).toBeNull();
  expect(() => document.querySelector("#123")).toThrow();

  // Prepending a duplicate id must return the new first element in tree order.
  const prepended = document.createElement("div");
  prepended.id = "portal-target";
  prepended.setAttribute("data-order", "0");
  document.body.prepend(prepended);
  expect(
    document.querySelector("#portal-target")?.getAttribute("data-order"),
  ).toBe("0");

  // Same tree-order guarantee for label.control when a duplicate id is prepended.
  const label = document.createElement("label");
  label.setAttribute("for", "dup-input");
  const laterInput = document.createElement("input");
  laterInput.id = "dup-input";
  laterInput.setAttribute("data-order", "2");
  document.body.append(label, laterInput);
  const earlierInput = document.createElement("input");
  earlierInput.id = "dup-input";
  earlierInput.setAttribute("data-order", "1");
  document.body.prepend(earlierInput);
  expect(label.control).toBe(earlierInput);
});

test("preserves lazy inline style attribute syncing on HTML and SVG elements", () => {
  const div = document.createElement("div");
  document.body.appendChild(div);
  expect(getComputedStyle(div).display).toBe("block");

  div.style.display = "flex";
  expect(div.getAttribute("style")).toBe("display: flex;");
  expect(getComputedStyle(div).display).toBe("flex");

  div.setAttribute("style", "opacity: 0.5;");
  expect(div.style.opacity).toBe("0.5");
  expect(getComputedStyle(div).opacity).toBe("0.5");

  div.removeAttribute("style");
  expect(div.style.opacity).toBe("");
  expect(getComputedStyle(div).display).toBe("block");

  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  svg.setAttribute("style", "visibility: hidden;");
  document.body.appendChild(svg);
  expect(svg.style.visibility).toBe("hidden");
  expect(getComputedStyle(svg).visibility).toBe("hidden");
});
