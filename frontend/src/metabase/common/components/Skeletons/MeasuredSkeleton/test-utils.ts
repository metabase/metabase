type Rect = { left: number; top: number; width: number; height: number };

/** What a browser computes for an element nothing has styled. */
const BROWSER_DEFAULT_STYLES = `
  * {
    background-color: transparent;
    background-image: none;
    box-shadow: none;
    font-size: 16px;
    overflow-x: visible;
    overflow-y: visible;
  }
`;

const textRects = new Map<string, DOMRect[]>();
let defaultStyles: HTMLStyleElement | undefined;

const toDOMRect = ({ left, top, width, height }: Rect) =>
  new DOMRect(left, top, width, height);

const toRectList = (rects: DOMRect[]): DOMRectList =>
  Object.assign([...rects], { item: (index: number) => rects[index] ?? null });

/**
 * jsdom lays nothing out and computes none of a browser's default styles. This
 * gives every element those defaults, and lets a spec say where its elements
 * and text are with `placeElement` and `placeText`. Undo it with
 * `restoreLayout`.
 */
export function mockLayout(): void {
  defaultStyles = document.createElement("style");
  defaultStyles.textContent = BROWSER_DEFAULT_STYLES;
  document.head.append(defaultStyles);

  jest
    .spyOn(Range.prototype, "getClientRects")
    .mockImplementation(function (this: Range) {
      const text = this.startContainer.textContent?.trim() ?? "";
      return toRectList(textRects.get(text) ?? []);
    });
}

export function restoreLayout(): void {
  defaultStyles?.remove();
  defaultStyles = undefined;
  textRects.clear();
  jest.restoreAllMocks();
}

/** Lays the element out at `rect`, in viewport coordinates. */
export function placeElement(element: Element, rect: Rect): void {
  jest.spyOn(element, "getBoundingClientRect").mockReturnValue(toDOMRect(rect));
}

/**
 * Lays out the text node that reads `text`, ignoring the whitespace around it,
 * on one line for each of `lines`.
 */
export function placeText(text: string, ...lines: Rect[]): void {
  textRects.set(text, lines.map(toDOMRect));
}
