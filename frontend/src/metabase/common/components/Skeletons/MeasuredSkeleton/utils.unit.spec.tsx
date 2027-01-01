import type { CSSProperties, ReactNode } from "react";

import { render, screen } from "__support__/ui";

import { SKELETON_HINTS } from "../constants";

import {
  mockLayout,
  placeElement,
  placeText,
  restoreLayout,
} from "./test-utils";
import { isTransparent, measureBones } from "./utils";

interface SetupOpts {
  /** The sample to measure. */
  sample: ReactNode;
}

const setup = ({ sample }: SetupOpts) => {
  render(
    <>
      <div data-testid="sample">{sample}</div>
      <div data-testid="layer" />
    </>,
  );

  const measure = () =>
    measureBones(screen.getByTestId("sample"), screen.getByTestId("layer"));

  return { measure };
};

const SURFACES: { name: string; style: CSSProperties }[] = [
  { name: "a background color", style: { backgroundColor: "rgb(0, 0, 255)" } },
  {
    name: "a background image",
    style: { backgroundImage: "linear-gradient(red, blue)" },
  },
  { name: "a border on every side", style: { border: "1px solid black" } },
  { name: "a shadow", style: { boxShadow: "0 1px 2px black" } },
];

describe("measureBones", () => {
  beforeEach(() => {
    mockLayout();
  });

  afterEach(() => {
    restoreLayout();
  });

  it("draws nothing for a sample that isn't laid out", () => {
    const { measure } = setup({
      sample: (
        <div>
          <p>Total sales</p>
          <img alt="" />
        </div>
      ),
    });

    expect(measure().bones).toEqual([]);
  });

  describe("text", () => {
    it("draws a bar for each run of text", () => {
      const { measure } = setup({
        sample: (
          <div>
            <h2>Total sales</h2>
            <p>Last 30 days</p>
          </div>
        ),
      });
      placeText("Total sales", { left: 10, top: 10, width: 120, height: 20 });
      placeText("Last 30 days", { left: 10, top: 40, width: 90, height: 20 });

      const { bones } = measure();

      expect(bones).toHaveLength(2);
      expect(bones).toContainEqual(
        expect.objectContaining({ left: 10, width: 120 }),
      );
      expect(bones).toContainEqual(
        expect.objectContaining({ left: 10, width: 90 }),
      );
    });

    it("draws a bar for each line a run of text wraps onto", () => {
      const { measure } = setup({
        sample: <p>A description long enough to wrap</p>,
      });
      placeText(
        "A description long enough to wrap",
        { left: 10, top: 10, width: 200, height: 20 },
        { left: 10, top: 30, width: 60, height: 20 },
      );

      const { bones } = measure();

      expect(bones).toHaveLength(2);
      expect(bones).toContainEqual(
        expect.objectContaining({ left: 10, width: 200 }),
      );
      expect(bones).toContainEqual(
        expect.objectContaining({ left: 10, width: 60 }),
      );
    });

    it("centers a bar on its line, no taller than the type", () => {
      const { measure } = setup({
        sample: <p style={{ fontSize: 20 }}>Total sales</p>,
      });
      placeText("Total sales", { left: 10, top: 100, width: 120, height: 30 });

      const [bar] = measure().bones;

      expect(bar.top + bar.height / 2).toBe(115);
      expect(bar.height).toBeGreaterThan(10);
      expect(bar.height).toBeLessThanOrEqual(20);
    });

    it("doesn't draw a bar taller than its line", () => {
      const { measure } = setup({
        sample: <p style={{ fontSize: 20 }}>Total sales</p>,
      });
      placeText("Total sales", { left: 10, top: 100, width: 120, height: 8 });

      expect(measure().bones).toEqual([
        expect.objectContaining({ top: 100, height: 8 }),
      ]);
    });

    it("draws one bar for words close together on a line", () => {
      const { measure } = setup({
        sample: (
          <p>
            <b>Total</b> <span>sales</span>
          </p>
        ),
      });
      placeText("Total", { left: 10, top: 10, width: 40, height: 20 });
      placeText("sales", { left: 54, top: 10, width: 40, height: 20 });

      expect(measure().bones).toEqual([
        expect.objectContaining({ left: 10, width: 84 }),
      ]);
    });

    it("draws separate bars for text far apart on a line", () => {
      const { measure } = setup({
        sample: (
          <div>
            <span>Name</span>
            <span>Updated</span>
          </div>
        ),
      });
      placeText("Name", { left: 10, top: 10, width: 40, height: 20 });
      placeText("Updated", { left: 200, top: 10, width: 60, height: 20 });

      const { bones } = measure();

      expect(bones).toHaveLength(2);
      expect(bones).toContainEqual(
        expect.objectContaining({ left: 10, width: 40 }),
      );
      expect(bones).toContainEqual(
        expect.objectContaining({ left: 200, width: 60 }),
      );
    });

    it("draws separate bars for text on different lines", () => {
      const { measure } = setup({
        sample: (
          <div>
            <span>Name</span>
            <span>Updated</span>
          </div>
        ),
      });
      placeText("Name", { left: 10, top: 10, width: 40, height: 20 });
      placeText("Updated", { left: 54, top: 40, width: 60, height: 20 });

      expect(measure().bones).toHaveLength(2);
    });

    it("draws nothing for whitespace", () => {
      const { measure } = setup({ sample: <p> </p> });
      placeText("", { left: 10, top: 10, width: 4, height: 20 });

      expect(measure().bones).toEqual([]);
    });
  });

  describe("images and controls", () => {
    it("draws one block for an image, with the image's own radius", () => {
      const { measure } = setup({
        sample: <img alt="Avatar" style={{ borderRadius: "50%" }} />,
      });
      const image = screen.getByRole("img");
      placeElement(image, { left: 10, top: 20, width: 32, height: 32 });

      const { bones, covered } = measure();

      expect(bones).toEqual([
        { left: 10, top: 20, width: 32, height: 32, radius: "50%" },
      ]);
      expect(covered).toEqual(new Set([image]));
    });

    it("draws one block for an icon, whatever it's drawn from", () => {
      const { measure } = setup({
        sample: (
          <svg role="img" aria-label="Chart">
            <text>42</text>
            <rect style={{ backgroundColor: "rgb(0, 0, 255)" }} />
          </svg>
        ),
      });
      placeElement(screen.getByRole("img"), {
        left: 10,
        top: 20,
        width: 16,
        height: 16,
      });
      placeText("42", { left: 12, top: 22, width: 10, height: 10 });

      expect(measure().bones).toEqual([
        expect.objectContaining({ left: 10, top: 20, width: 16, height: 16 }),
      ]);
    });

    it("draws one block for an input, with the input's own radius", () => {
      const { measure } = setup({
        sample: <input aria-label="Name" style={{ borderRadius: "8px" }} />,
      });
      const input = screen.getByRole("textbox");
      placeElement(input, { left: 10, top: 20, width: 200, height: 40 });

      const { bones, covered } = measure();

      expect(bones).toEqual([
        { left: 10, top: 20, width: 200, height: 40, radius: "8px" },
      ]);
      expect(covered).toEqual(new Set([input]));
    });
  });

  describe("elements with a surface", () => {
    it.each(SURFACES)(
      "draws one block for an element with $name and one run of text",
      ({ style }) => {
        const { measure } = setup({
          sample: (
            <div
              data-testid="element"
              style={{ ...style, borderRadius: "4px" }}
            >
              Save
            </div>
          ),
        });
        const button = screen.getByTestId("element");
        placeElement(button, { left: 10, top: 20, width: 80, height: 32 });
        placeText("Save", { left: 30, top: 28, width: 40, height: 16 });

        const { bones, covered } = measure();

        expect(bones).toEqual([
          { left: 10, top: 20, width: 80, height: 32, radius: "4px" },
        ]);
        expect(covered).toEqual(new Set([button]));
      },
    );

    it("draws one block for an element with a surface and no text", () => {
      const { measure } = setup({
        sample: (
          <div
            data-testid="swatch"
            style={{ backgroundColor: "rgb(0, 0, 255)" }}
          />
        ),
      });
      const swatch = screen.getByTestId("swatch");
      placeElement(swatch, { left: 10, top: 20, width: 24, height: 24 });

      const { bones, covered } = measure();

      expect(bones).toEqual([
        expect.objectContaining({ left: 10, top: 20, width: 24, height: 24 }),
      ]);
      expect(covered).toEqual(new Set([swatch]));
    });

    it("draws one block for a surface whose words share a line", () => {
      const { measure } = setup({
        sample: (
          <button style={{ backgroundColor: "rgb(0, 0, 255)" }}>
            <b>Save</b> <span>changes</span>
          </button>
        ),
      });
      placeElement(screen.getByRole("button"), {
        left: 10,
        top: 20,
        width: 140,
        height: 32,
      });
      placeText("Save", { left: 30, top: 28, width: 40, height: 16 });
      placeText("changes", { left: 74, top: 28, width: 56, height: 16 });

      expect(measure().bones).toEqual([
        expect.objectContaining({ left: 10, top: 20, width: 140, height: 32 }),
      ]);
    });

    it("keeps a surface that holds several runs of text and draws what's inside", () => {
      const { measure } = setup({
        sample: (
          <section
            aria-label="Card"
            style={{ backgroundColor: "rgb(255, 255, 255)" }}
          >
            <h2>Total sales</h2>
            <p>Last 30 days</p>
          </section>
        ),
      });
      placeElement(screen.getByRole("region"), {
        left: 0,
        top: 0,
        width: 300,
        height: 100,
      });
      placeText("Total sales", { left: 10, top: 10, width: 120, height: 20 });
      placeText("Last 30 days", { left: 10, top: 40, width: 90, height: 20 });

      const { bones, covered } = measure();

      expect(bones).toHaveLength(2);
      expect(bones).toContainEqual(
        expect.objectContaining({ left: 10, width: 120 }),
      );
      expect(bones).toContainEqual(
        expect.objectContaining({ left: 10, width: 90 }),
      );
      expect(covered.size).toBe(0);
    });

    it.each<{ name: string; style: CSSProperties }>([
      {
        name: "a transparent background",
        style: { backgroundColor: "rgba(0, 0, 255, 0)" },
      },
      {
        name: "a border on one side only",
        style: { borderBottom: "1px solid black" },
      },
      {
        name: "a transparent border",
        style: { border: "1px solid transparent" },
      },
    ])("doesn't count $name as a surface", ({ style }) => {
      // Not a button: browsers give buttons a border of their own
      const { measure } = setup({
        sample: (
          <div data-testid="element" style={style}>
            Save
          </div>
        ),
      });
      placeElement(screen.getByTestId("element"), {
        left: 10,
        top: 20,
        width: 80,
        height: 32,
      });
      placeText("Save", { left: 30, top: 28, width: 40, height: 16 });

      const { bones, covered } = measure();

      expect(bones).toEqual([expect.objectContaining({ left: 30, width: 40 })]);
      expect(covered.size).toBe(0);
    });

    it("doesn't count a background the color of what's behind it as a surface", () => {
      // As table cells paint the page color to stay opaque when they stick
      const { measure } = setup({
        sample: (
          <div
            style={{ backgroundColor: "rgb(255, 255, 255)" }}
            {...SKELETON_HINTS.frame}
          >
            <div
              data-testid="cell"
              style={{ backgroundColor: "rgb(255, 255, 255)" }}
            >
              Save
            </div>
          </div>
        ),
      });
      placeElement(screen.getByTestId("cell"), {
        left: 10,
        top: 20,
        width: 80,
        height: 32,
      });
      placeText("Save", { left: 30, top: 28, width: 40, height: 16 });

      const { bones, covered } = measure();

      expect(bones).toEqual([expect.objectContaining({ left: 30, width: 40 })]);
      expect(covered.size).toBe(0);
    });

    it("counts a background that differs from what's behind it as a surface", () => {
      const { measure } = setup({
        sample: (
          <div
            style={{ backgroundColor: "rgb(255, 255, 255)" }}
            {...SKELETON_HINTS.frame}
          >
            <div
              data-testid="pill"
              style={{ backgroundColor: "rgb(0, 0, 255)" }}
            >
              Save
            </div>
          </div>
        ),
      });
      const pill = screen.getByTestId("pill");
      placeElement(pill, { left: 10, top: 20, width: 80, height: 32 });
      placeText("Save", { left: 30, top: 28, width: 40, height: 16 });

      const { covered } = measure();

      expect(covered).toEqual(new Set([pill]));
    });

    it("doesn't count an element without a box of its own as a surface", () => {
      // `display: contents` paints no background, so there's nothing to cover
      const { measure } = setup({
        sample: (
          <div
            data-testid="wrapper"
            style={{ display: "contents", backgroundColor: "rgb(0, 0, 255)" }}
          >
            Save
          </div>
        ),
      });
      placeText("Save", { left: 30, top: 28, width: 40, height: 16 });

      const { bones, covered } = measure();

      expect(bones).toEqual([expect.objectContaining({ left: 30, width: 40 })]);
      expect(covered.size).toBe(0);
    });
  });

  describe("isTransparent", () => {
    it.each([
      "transparent",
      "rgba(0, 0, 255, 0)",
      "rgba(0, 0, 0, 0)",
      "color(srgb 0 0 1 / 0)",
      "oklch(0.5 0.2 240 / 0)",
    ])("reads %p as transparent", (color) => {
      expect(isTransparent(color)).toBe(true);
    });

    it.each([
      "rgb(0, 0, 0)",
      "rgb(255, 128, 0)",
      "rgba(0, 0, 255, 0.5)",
      // An opaque color whose last channel is zero, as `color-mix()` computes to
      "color(srgb 1 0.5 0)",
      "color(srgb 0 0 0)",
      "color(srgb 0 0 1 / 0.1)",
      "oklch(0.5 0.2 0)",
    ])("reads %p as a color that shows", (color) => {
      expect(isTransparent(color)).toBe(false);
    });
  });

  describe("hints", () => {
    it("keeps the surface of a frame and draws what's inside", () => {
      const { measure } = setup({
        sample: (
          <button
            style={{ backgroundColor: "rgb(0, 0, 255)" }}
            {...SKELETON_HINTS.frame}
          >
            Save
          </button>
        ),
      });
      placeElement(screen.getByRole("button"), {
        left: 10,
        top: 20,
        width: 80,
        height: 32,
      });
      placeText("Save", { left: 30, top: 28, width: 40, height: 16 });

      const { bones, covered } = measure();

      expect(bones).toEqual([expect.objectContaining({ left: 30, width: 40 })]);
      expect(covered.size).toBe(0);
    });

    it("draws one block for a block, whatever it holds", () => {
      const { measure } = setup({
        sample: (
          <article {...SKELETON_HINTS.block}>
            <h2>Total sales</h2>
            <p>Last 30 days</p>
          </article>
        ),
      });
      const article = screen.getByRole("article");
      placeElement(article, { left: 0, top: 0, width: 300, height: 100 });
      placeText("Total sales", { left: 10, top: 10, width: 120, height: 20 });
      placeText("Last 30 days", { left: 10, top: 40, width: 90, height: 20 });

      const { bones, covered } = measure();

      expect(bones).toEqual([
        expect.objectContaining({ left: 0, top: 0, width: 300, height: 100 }),
      ]);
      expect(covered).toEqual(new Set([article]));
    });

    it.each([
      { name: "keep", hint: SKELETON_HINTS.keep },
      { name: "ignore", hint: SKELETON_HINTS.ignore },
    ])("draws nothing for a subtree marked $name", ({ hint }) => {
      const { measure } = setup({
        sample: (
          <div data-testid="hinted" {...hint}>
            <p>Total sales</p>
            <img alt="Avatar" />
            <button style={{ backgroundColor: "rgb(0, 0, 255)" }}>Save</button>
          </div>
        ),
      });
      placeElement(screen.getByTestId("hinted"), {
        left: 0,
        top: 0,
        width: 300,
        height: 100,
      });
      placeText("Total sales", { left: 10, top: 10, width: 120, height: 20 });
      placeElement(screen.getByRole("img"), {
        left: 10,
        top: 40,
        width: 32,
        height: 32,
      });
      placeElement(screen.getByRole("button"), {
        left: 60,
        top: 40,
        width: 80,
        height: 32,
      });
      placeText("Save", { left: 80, top: 48, width: 40, height: 16 });

      const { bones, covered } = measure();

      expect(bones).toEqual([]);
      expect(covered.size).toBe(0);
    });
  });

  describe("hidden elements", () => {
    it.each<{ name: string; style: CSSProperties }>([
      { name: "display: none", style: { display: "none" } },
      { name: "visibility: hidden", style: { visibility: "hidden" } },
      { name: "opacity: 0", style: { opacity: 0 } },
    ])("draws nothing for an element hidden with $name", ({ style }) => {
      const { measure } = setup({
        sample: (
          <div>
            <div style={style}>
              <p>Hidden text</p>
              <img alt="Avatar" />
            </div>
            <p>Shown text</p>
          </div>
        ),
      });
      placeText("Hidden text", { left: 10, top: 10, width: 120, height: 20 });
      placeElement(screen.getByAltText("Avatar"), {
        left: 10,
        top: 40,
        width: 32,
        height: 32,
      });
      placeText("Shown text", { left: 10, top: 80, width: 70, height: 20 });

      const { bones, covered } = measure();

      expect(bones).toEqual([expect.objectContaining({ left: 10, width: 70 })]);
      expect(covered.size).toBe(0);
    });
  });

  describe("clipping", () => {
    const CLIPPING: CSSProperties = {
      overflowX: "hidden",
      overflowY: "hidden",
    };

    it("clips a bar to an ancestor that hides its overflow", () => {
      const { measure } = setup({
        sample: (
          <div data-testid="cell" style={CLIPPING}>
            <span>A name too long for its cell</span>
          </div>
        ),
      });
      placeElement(screen.getByTestId("cell"), {
        left: 0,
        top: 0,
        width: 100,
        height: 40,
      });
      placeText("A name too long for its cell", {
        left: 20,
        top: 10,
        width: 300,
        height: 20,
      });

      expect(measure().bones).toEqual([
        expect.objectContaining({ left: 20, width: 80 }),
      ]);
    });

    it("clips a block to an ancestor that hides its overflow", () => {
      const { measure } = setup({
        sample: (
          <div data-testid="viewport" style={CLIPPING}>
            <img alt="Banner" />
          </div>
        ),
      });
      placeElement(screen.getByTestId("viewport"), {
        left: 0,
        top: 0,
        width: 100,
        height: 40,
      });
      placeElement(screen.getByRole("img"), {
        left: 50,
        top: 10,
        width: 200,
        height: 100,
      });

      expect(measure().bones).toEqual([
        expect.objectContaining({ left: 50, top: 10, width: 50, height: 30 }),
      ]);
    });

    it("draws nothing for what an ancestor clips away entirely", () => {
      const { measure } = setup({
        sample: (
          <div data-testid="list" style={CLIPPING}>
            <p>Scrolled out of view</p>
            <img alt="Avatar" />
          </div>
        ),
      });
      placeElement(screen.getByTestId("list"), {
        left: 0,
        top: 0,
        width: 100,
        height: 40,
      });
      placeText("Scrolled out of view", {
        left: 10,
        top: 60,
        width: 80,
        height: 20,
      });
      placeElement(screen.getByRole("img"), {
        left: 10,
        top: 90,
        width: 32,
        height: 32,
      });

      expect(measure().bones).toEqual([]);
    });

    it("draws nothing inside a collapsed element that hides its overflow", () => {
      const { measure } = setup({
        sample: (
          <div data-testid="collapsed" style={CLIPPING}>
            <p>Collapsed text</p>
          </div>
        ),
      });
      placeElement(screen.getByTestId("collapsed"), {
        left: 0,
        top: 0,
        width: 100,
        height: 0,
      });
      placeText("Collapsed text", { left: 10, top: 0, width: 80, height: 20 });

      expect(measure().bones).toEqual([]);
    });

    it("doesn't clip to an ancestor that shows its overflow", () => {
      const { measure } = setup({
        sample: (
          <div data-testid="cell">
            <span>A name too long for its cell</span>
          </div>
        ),
      });
      placeElement(screen.getByTestId("cell"), {
        left: 0,
        top: 0,
        width: 100,
        height: 40,
      });
      placeText("A name too long for its cell", {
        left: 20,
        top: 10,
        width: 300,
        height: 20,
      });

      expect(measure().bones).toEqual([
        expect.objectContaining({ left: 20, width: 300 }),
      ]);
    });
  });

  describe("position", () => {
    it("positions bones relative to the layer", () => {
      const { measure } = setup({
        sample: (
          <div>
            <img alt="Avatar" />
            <p>Total sales</p>
          </div>
        ),
      });
      placeElement(screen.getByTestId("layer"), {
        left: 100,
        top: 50,
        width: 400,
        height: 300,
      });
      placeElement(screen.getByRole("img"), {
        left: 110,
        top: 70,
        width: 32,
        height: 32,
      });
      placeText("Total sales", { left: 160, top: 70, width: 120, height: 8 });

      const { bones } = measure();

      expect(bones).toHaveLength(2);
      expect(bones).toContainEqual(
        expect.objectContaining({ left: 10, top: 20, width: 32, height: 32 }),
      );
      expect(bones).toContainEqual(
        expect.objectContaining({ left: 60, top: 20, width: 120, height: 8 }),
      );
    });

    it("undoes the scale of a layer that's drawn scaled", () => {
      const { measure } = setup({ sample: <img alt="Avatar" /> });
      const layer = screen.getByTestId("layer");
      jest.spyOn(layer, "offsetWidth", "get").mockReturnValue(400);
      jest.spyOn(layer, "offsetHeight", "get").mockReturnValue(300);
      placeElement(layer, { left: 100, top: 50, width: 200, height: 150 });
      placeElement(screen.getByRole("img"), {
        left: 110,
        top: 70,
        width: 16,
        height: 16,
      });

      expect(measure().bones).toEqual([
        expect.objectContaining({ left: 20, top: 40, width: 32, height: 32 }),
      ]);
    });
  });
});
