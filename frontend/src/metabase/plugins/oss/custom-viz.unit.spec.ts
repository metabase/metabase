import type { CreateCustomVisualization } from "custom-viz";

import { PLUGIN_CUSTOM_VIZ } from "./custom-viz";

describe("PLUGIN_CUSTOM_VIZ.registerCustomVizPlugin (OSS)", () => {
  it("throws, naming the plugin, instead of registering it", () => {
    const factory = jest.fn<
      ReturnType<CreateCustomVisualization<Record<string, unknown>>>,
      Parameters<CreateCustomVisualization<Record<string, unknown>>>
    >();

    expect(() =>
      PLUGIN_CUSTOM_VIZ.registerCustomVizPlugin(factory, "my-viz", 1),
    ).toThrow(/custom viz plugin "my-viz".*no custom viz support/);
    expect(factory).not.toHaveBeenCalled();
  });
});
