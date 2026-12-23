import { describe, expect, it } from "vitest";

import { version } from "../package.json";

import {
  generateIconSvg,
  generateIndexTsx,
  generateManifest,
  generatePackageJson,
} from "./templates";

describe("text templates", () => {
  it("generatePackageJson substitutes name and version", () => {
    const pkg = JSON.parse(generatePackageJson("my-custom-viz"));
    expect(pkg.name).toBe("my-custom-viz");
    expect(pkg.devDependencies["@metabase/custom-viz"]).toBe(version);
  });

  it("generateIndexTsx contains SDK import", () => {
    expect(generateIndexTsx("My Viz")).toContain('from "@metabase/custom-viz"');
  });

  it("generateIndexTsx substitutes display name", () => {
    const source = generateIndexTsx("My Viz");
    expect(source).toContain('getName: () => "My Viz"');
  });

  it("generateManifest substitutes name", () => {
    const manifest = JSON.parse(generateManifest("my-viz"));
    expect(manifest.name).toBe("my-viz");
  });

  it("generateManifest declares support for this branch's Metabase release", () => {
    const metabaseRelease = 66;
    const { metabase } = JSON.parse(generateManifest("my-viz"));
    const [, min, max] = metabase.version.match(/^>=1\.(\d+) <1\.(\d+)$/);
    expect(Number(min)).toBeLessThanOrEqual(metabaseRelease);
    expect(Number(max)).toBeGreaterThan(metabaseRelease);
  });

  it("generateIconSvg strokes with current color", () => {
    const svg = generateIconSvg();
    expect(svg).toContain('stroke="currentColor"');
    expect(svg).not.toContain('stroke="black"');
  });
});
