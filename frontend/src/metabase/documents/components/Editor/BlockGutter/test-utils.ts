export const BLOCK_HEIGHT = 40;
export const BLOCK_GAP = 20;
export const BLOCK_LEFT = 100;

/** Top of the top-level block at `index` in the layout of `mockBlockLayout` */
export const getBlockTop = (index: number) =>
  index * (BLOCK_HEIGHT + BLOCK_GAP);

/**
 * jsdom has no layout. Gives the top-level blocks of the editor a column
 * layout: each is `BLOCK_HEIGHT` high, with `BLOCK_GAP` between two blocks.
 */
export const mockBlockLayout = () =>
  jest
    .spyOn(Element.prototype, "getBoundingClientRect")
    .mockImplementation(function (this: Element) {
      const parent = this.parentElement;
      if (!parent?.classList.contains("ProseMirror")) {
        return new DOMRect();
      }
      const index = Array.from(parent.children).indexOf(this);
      return new DOMRect(BLOCK_LEFT, getBlockTop(index), 600, BLOCK_HEIGHT);
    });
