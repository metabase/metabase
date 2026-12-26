// Checks that the harness's jsdom fast paths match jest's jsdom environment on
// label-control lookup, #id querySelector, lazy inline styles and computed styles.

afterEach(() => {
  document.head.innerHTML = "";
  document.body.innerHTML = "";
});

// Runs first on a brand-new document before any fallback getComputedStyle
// initializes jsdom's lazy _styleSheets list.
test("flushes deferred Mantine styles on a fresh document and preserves cascade order", () => {
  const firstStyle = document.createElement("style");
  firstStyle.setAttribute("data-mantine-styles", "true");
  firstStyle.textContent = ":root, :host { --mantine-color-brand: #509ee3; }";
  document.head.appendChild(firstStyle);
  expect(
    getComputedStyle(document.documentElement)
      .getPropertyValue("--mantine-color-brand")
      .trim(),
  ).toBe("#509ee3");

  document.head.innerHTML = "";
  const detachedBeforeFlush = document.createElement("style");
  detachedBeforeFlush.setAttribute("data-mantine-styles", "true");
  detachedBeforeFlush.textContent = ":root { --mantine-removed: 1px; }";
  document.head.appendChild(detachedBeforeFlush);
  detachedBeforeFlush.remove();
  expect(document.styleSheets.length).toBe(0);

  const singleStyle = document.createElement("style");
  singleStyle.setAttribute("data-mantine-styles", "true");
  singleStyle.textContent = ":root { --mantine-single: 1px; }";
  document.head.appendChild(singleStyle);
  expect(singleStyle.sheet?.cssRules.length).toBe(1);

  document.head.innerHTML = "";
  const docSheetsStyle = document.createElement("style");
  docSheetsStyle.setAttribute("data-mantine-styles", "classes");
  docSheetsStyle.textContent =
    "@media (min-width: 40em) { .mantine-hidden { display: none; } }";
  document.head.appendChild(docSheetsStyle);
  expect(document.styleSheets.length).toBe(1);

  document.head.innerHTML = "";
  const mantineBase = document.createElement("style");
  mantineBase.setAttribute("data-mantine-styles", "true");
  mantineBase.textContent = ":root { --mantine-override: #111111; }";
  const appOverride = document.createElement("style");
  appOverride.textContent = ":root { --mantine-override: #222222; }";
  document.head.append(mantineBase, appOverride);
  expect(
    getComputedStyle(document.documentElement)
      .getPropertyValue("--mantine-override")
      .trim(),
  ).toBe("#222222");
  expect(Array.from(document.styleSheets)).toEqual([
    mantineBase.sheet,
    appOverride.sheet,
  ]);

  document.head.innerHTML = "";
  const deferredA = document.createElement("style");
  deferredA.setAttribute("data-mantine-styles", "true");
  deferredA.textContent = ":root { --order-test: first; }";
  const deferredB = document.createElement("style");
  deferredB.setAttribute("data-mantine-styles", "true");
  deferredB.textContent = ":root { --order-test: second; }";
  document.head.append(deferredA, deferredB);
  expect(deferredB.sheet?.cssRules.length).toBe(1);
  expect(Array.from(document.styleSheets)).toEqual([
    deferredA.sheet,
    deferredB.sheet,
  ]);
  expect(
    getComputedStyle(document.documentElement)
      .getPropertyValue("--order-test")
      .trim(),
  ).toBe("second");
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

test("matches jsdom computed style defaults, inheritance, stylesheet rules and Proxy invariants", () => {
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
  expect(getComputedStyle(document.getElementById("closed-dlg")).display).toBe(
    "none",
  );
  expect(getComputedStyle(document.getElementById("open-dlg")).display).toBe(
    "",
  );
  expect(getComputedStyle(document.getElementById("attr-hidden")).display).toBe(
    "none",
  );
  expect(getComputedStyle(document.getElementById("rt")).display).toBe("block");
  expect(getComputedStyle(document.getElementById("rp")).display).toBe("none");

  const childStyle = getComputedStyle(document.getElementById("child"));
  expect(childStyle.visibility).toBe("hidden");
  expect(childStyle.pointerEvents).toBe("none");
  expect(childStyle.getPropertyValue("pointer-events")).toBe("none");
  expect(childStyle.getPropertyValue("pointerEvents")).toBe("");
  expect(
    getComputedStyle(document.getElementById("unset-child")).visibility,
  ).toBe("hidden");

  const style = document.createElement("style");
  style.setAttribute("data-mantine-styles", "true");
  style.textContent = `
    :root, :host { --mantine-color-brand: #509ee3; }
  `;
  document.head.appendChild(style);
  expect(
    getComputedStyle(document.documentElement)
      .getPropertyValue("--mantine-color-brand")
      .trim(),
  ).toBe("#509ee3");
  expect(style.sheet?.cssRules.length).toBeGreaterThan(0);

  const rulesStyle = document.createElement("style");
  rulesStyle.textContent = `
    .flex-box { display: flex; }
    input:disabled { display: none; }
    button:disabled { opacity: 0.5; }
    @media (min-width: 40em) { .media-ignored { display: none; } }
    @media screen { .media-screen { display: inline; } }
  `;
  document.head.appendChild(rulesStyle);

  const box = document.createElement("div");
  box.className = "flex-box media-ignored";
  document.body.appendChild(box);
  const boxStyle = getComputedStyle(box);
  expect(boxStyle instanceof CSSStyleDeclaration).toBe(true);
  expect(boxStyle.display).toBe("flex");
  expect(boxStyle.overflow).toBe("");
  expect(boxStyle.overflowX).toBe("");
  expect(boxStyle.overflowY).toBe("");
  expect(boxStyle.position).toBe("");
  expect(getComputedStyle(document.getElementById("closed-dlg")).position).toBe(
    "absolute",
  );
  expect(typeof boxStyle.toString).toBe("function");
  expect(typeof boxStyle.hasOwnProperty).toBe("function");
  expect(String(boxStyle)).toBe("[object Object]");
  expect(Object.keys(boxStyle).length).toBeGreaterThan(0);

  const disabledInput = document.createElement("input");
  disabledInput.disabled = true;
  const disabledButton = document.createElement("button");
  disabledButton.disabled = true;
  document.body.append(disabledInput, disabledButton);
  expect(getComputedStyle(disabledInput).display).toBe("none");
  expect(getComputedStyle(disabledButton).opacity).toBe("0.5");

  box.className = "media-screen";
  expect(getComputedStyle(box).display).toBe("inline");
  expect(() => getComputedStyle(null)).toThrow(TypeError);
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
  document.body.append(label, laterInput);
  const earlierInput = document.createElement("input");
  earlierInput.id = "dup-input";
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
