import Color, { type ColorInstance } from "color";

export function tryParseColor(color: string): ColorInstance | undefined {
  try {
    return Color(color);
  } catch {
    return undefined;
  }
}

export function getHexColor(color: string) {
  // Convert color values to hex format since Apache Batik (SVG renderer used in static visualizations)
  // doesn't support functional color notations like hsla(), rgba(), etc.
  return tryParseColor(color)?.hex();
}
