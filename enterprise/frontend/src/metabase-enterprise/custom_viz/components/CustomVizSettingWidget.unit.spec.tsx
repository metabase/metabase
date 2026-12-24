import { render, screen, waitFor } from "@testing-library/react";
import type { WidgetMount } from "custom-viz";
import type { ComponentType } from "react";
import { createRoot } from "react-dom/client";

import { checkNotNull } from "metabase/utils/types";
import type { CustomVizSettingWidgetProps } from "metabase/viz-core";
import { createMockCustomVizPluginRuntime } from "metabase-types/api/mocks";

import { type PluginWidgetProps, wrapPluginWidget } from "../widget-mount";

import { CustomVizSettingWidget } from "./CustomVizSettingWidget";

type TestWidgetProps = PluginWidgetProps & { title?: string };

const WIDGET_PROPS: CustomVizSettingWidgetProps = {
  id: "custom:demo-viz:setting",
  value: 1,
  onChange: jest.fn(),
  onChangeSettings: jest.fn(),
};

function TestWidget({ title }: TestWidgetProps) {
  return (
    <div data-testid="plugin-widget">
      <h1>{title}</h1>
    </div>
  );
}

/** Plugin mount that mirrors SDK `defineConfig` widget lifecycle. */
function makePluginWidgetMount(
  Widget: ComponentType<TestWidgetProps>,
): WidgetMount<TestWidgetProps> {
  return (container, initialProps) => {
    const root = createRoot(container);
    const renderWidget = (props: TestWidgetProps) => {
      root.render(<Widget {...props} />);
    };

    renderWidget(initialProps);

    return {
      update: renderWidget,
      unmount: () => root.unmount(),
    };
  };
}

function prepareWidget(pluginId = 1) {
  let mountCalls = 0;
  let widgetContainer: Element | null = null;
  const pluginMount = makePluginWidgetMount(TestWidget);
  const widgetMount: WidgetMount<TestWidgetProps> = (
    container,
    initialProps,
  ) => {
    mountCalls += 1;
    widgetContainer = container;
    return pluginMount(container, initialProps);
  };
  const mount = wrapPluginWidget(
    widgetMount,
    createMockCustomVizPluginRuntime({ id: pluginId }),
    "custom:demo-viz:",
  );
  return {
    mount,
    getMountCalls: () => mountCalls,
    getWidgetContainer: () => widgetContainer,
  };
}

function setup({
  pluginId = 1,
  widgetProps,
}: {
  widgetProps?: Partial<CustomVizSettingWidgetProps>;
  pluginId?: number;
}) {
  const { mount, getMountCalls, getWidgetContainer } = prepareWidget(pluginId);

  const { rerender, unmount } = render(
    <CustomVizSettingWidget
      mount={mount}
      widgetProps={{ ...WIDGET_PROPS, title: "Setting 1", ...widgetProps }}
    />,
  );

  return {
    getMountCalls,
    mount,
    rerender,
    unmount,
    getWidgetContainer,
  };
}

describe("CustomVizSettingWidget", () => {
  it("calls mount once with the container element and initial props", () => {
    const { getMountCalls } = setup({});

    expect(getMountCalls()).toBe(1);
    expect(
      screen.getByRole("heading", { name: "Setting 1" }),
    ).toBeInTheDocument();
  });

  it("calls update (not mount again) on prop change", () => {
    const { rerender, mount, getMountCalls } = setup({});

    rerender(
      <CustomVizSettingWidget
        mount={mount}
        widgetProps={{ ...WIDGET_PROPS, title: "Settings 2" }}
      />,
    );

    expect(getMountCalls()).toBe(1);
    expect(
      screen.getByRole("heading", { name: "Settings 2" }),
    ).toBeInTheDocument();
  });

  it("properly tears down the widget", () => {
    const { unmount } = setup({});

    expect(
      screen.getByRole("heading", { name: "Setting 1" }),
    ).toBeInTheDocument();

    unmount();

    expect(
      screen.queryByRole("heading", { name: "Setting 1" }),
    ).not.toBeInTheDocument();
  });

  it("stamps data-plugin-sandbox with the pluginId carried by the trusted mount", async () => {
    const { getWidgetContainer } = setup({ pluginId: 11 });

    await waitFor(() => {
      expect(getWidgetContainer()).toHaveAttribute("data-plugin-sandbox", "11");
    });
  });

  it("gives the plugin an element that does not lead to the host's React tree, which can hold a guest token", () => {
    const { getWidgetContainer } = setup({ pluginId: 11 });

    /* eslint-disable testing-library/no-node-access -- the element tree is what a plugin can walk */
    const container = checkNotNull(getWidgetContainer());
    const hostElement = checkNotNull(container.parentElement);
    const getFiberKeys = (element: Element) =>
      Object.keys(element).filter((key) => key.startsWith("__reactFiber$"));
    expect(getFiberKeys(container)).toEqual([]);
    // the host's own element has one, so the sandbox must not treat it as the
    // plugin's
    expect(getFiberKeys(hostElement)).toHaveLength(1);
    expect(hostElement.closest("[data-plugin-sandbox]")).toBeNull();
    /* eslint-enable testing-library/no-node-access */
  });
});
