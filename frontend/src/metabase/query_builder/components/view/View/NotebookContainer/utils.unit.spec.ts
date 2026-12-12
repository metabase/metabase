import { getSidePanelPlacement } from "./utils";

const MIN_NOTEBOOK_WIDTH = 640;

describe("getSidePanelPlacement", () => {
  it.each([
    { containerWidth: 956, previewWidth: 0, expected: "docked" },
    { containerWidth: 1600, previewWidth: 428, expected: "docked" },
    { containerWidth: 956, previewWidth: 428, expected: "overlay" },
    { containerWidth: 700, previewWidth: 0, expected: "overlay" },
    { containerWidth: 476, previewWidth: 476, expected: "overlay" },
  ])(
    "places the panel $expected in $containerWidth px with a $previewWidth px preview",
    ({ containerWidth, previewWidth, expected }) => {
      expect(
        getSidePanelPlacement({
          containerWidth,
          previewWidth,
          minNotebookWidth: MIN_NOTEBOOK_WIDTH,
        }),
      ).toBe(expected);
    },
  );
});
