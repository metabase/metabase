import userEvent from "@testing-library/user-event";

import { fireEvent, renderWithProviders, screen } from "__support__/ui";
import MetabaseSettings from "metabase/utils/settings";
import { registerVisualizations } from "metabase/visualizations/register";
import { createMockVisualizationProps } from "metabase/visualizations/types/mocks";
import { getComputedSettingsForSeries } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  Card,
  DatasetData,
  RowValue,
  VisualizationSettings,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDatasetData,
  createMockSingleSeries,
} from "metabase-types/api/mocks";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { PinMap, getPoints } from "./PinMap";

const createData = (cols: string[], rows: RowValue[][]) =>
  createMockDatasetData({
    cols: cols.map((name) => createMockColumn({ name })),
    rows,
  });

registerVisualizations();

describe("getPoints", () => {
  it("should filter out rows with null values in either the lat, long, or metric column", () => {
    const { points, warnings } = getPoints({
      data: createData(
        ["lat", "lng", "metric"],
        [
          [null, 0, 0],
          [0, null, 0],
          [0, 0, null],
          [0, 0, 0],
        ],
      ),
      latitudeColumnName: "lat",
      longitudeColumnName: "lng",
      metricColumnName: "metric",
    });

    expect(points).toEqual([[0, 0, 0]]);
    expect(warnings).toEqual([
      "We filtered out 3 row(s) containing null values.",
    ]);
  });

  it("should filter out rows only if the lat or long values are null for pin maps", () => {
    const { points, warnings } = getPoints({
      data: createData(
        ["lat", "lng", "metric"],
        [
          [null, 0, 0],
          [0, null, 0],
          [0, 0, null],
          [1, 2, null],
          [0, 0, 0],
        ],
      ),
      latitudeColumnName: "lat",
      longitudeColumnName: "lng",
      metricColumnName: "metric",
      isPinMap: true,
    });

    expect(points).toEqual([
      [0, 0, null],
      [1, 2, null],
      [0, 0, 0],
    ]);
    expect(warnings).toEqual([
      "We filtered out 2 row(s) containing null values.",
    ]);
  });

  it("should return no warnings when no rows are filtered out", () => {
    const { points, warnings } = getPoints({
      data: createData(
        ["lat", "lng", "metric"],
        [
          [0, 0, 0],
          [1, 2, 3],
        ],
      ),
      latitudeColumnName: "lat",
      longitudeColumnName: "lng",
      metricColumnName: "metric",
    });

    expect(points).toEqual([
      [0, 0, 0],
      [1, 2, 3],
    ]);
    expect(warnings).toEqual([]);
  });

  it("should fall back to world bounds when all rows are filtered out", () => {
    const { points, bounds, warnings } = getPoints({
      data: createData(["lat", "lng", "metric"], [[null, null, null]]),
      latitudeColumnName: "lat",
      longitudeColumnName: "lng",
      metricColumnName: "metric",
    });

    expect(points).toEqual([]);
    expect([
      bounds.getSouth(),
      bounds.getWest(),
      bounds.getNorth(),
      bounds.getEast(),
    ]).toEqual([-90, -180, 90, 180]);
    expect(warnings).toEqual([
      "We filtered out 1 row(s) containing null values.",
    ]);
  });

  it("should sum the metric of rows sharing the same grid cell (metabase#69659)", () => {
    const { points, rows, min, max, warnings } = getPoints({
      data: createMockDatasetData({
        cols: [
          createMockColumn({
            name: "lat",
            display_name: "Latitude",
            binning_info: { bin_width: 10 },
          }),
          createMockColumn({
            name: "lng",
            display_name: "Longitude",
            binning_info: { bin_width: 10 },
          }),
          createMockColumn({ name: "id" }),
          createMockColumn({ name: "count", display_name: "Count" }),
        ],
        rows: [
          [40, -80, 1, 1],
          [40, -80, 2, 1],
          [50, -70, 3, 4],
          [40, -80, 4, 1],
        ],
      }),
      latitudeColumnName: "lat",
      longitudeColumnName: "lng",
      metricColumnName: "count",
      isGridMap: true,
    });

    expect(points).toEqual([
      [40, -80, 3],
      [50, -70, 4],
    ]);
    expect(rows).toEqual([
      [40, -80, 1, 1],
      [50, -70, 3, 4],
    ]);
    expect(min).toBe(3);
    expect(max).toBe(4);
    expect(warnings).toEqual([
      '"Latitude", "Longitude" are unaggregated fields: if there is more than one row with the same values, their measure values will be summed.',
    ]);
  });

  it("should not warn or aggregate when grid cells are unique", () => {
    const { points, warnings } = getPoints({
      data: createData(
        ["lat", "lng", "metric"],
        [
          [40, -80, 1],
          [50, -70, 4],
        ],
      ),
      latitudeColumnName: "lat",
      longitudeColumnName: "lng",
      metricColumnName: "metric",
      isGridMap: true,
    });

    expect(points).toEqual([
      [40, -80, 1],
      [50, -70, 4],
    ]);
    expect(warnings).toEqual([]);
  });

  it("should not aggregate points that share coordinates outside grid maps", () => {
    const { points, warnings } = getPoints({
      data: createData(
        ["lat", "lng", "metric"],
        [
          [40, -80, 1],
          [40, -80, 1],
        ],
      ),
      latitudeColumnName: "lat",
      longitudeColumnName: "lng",
      metricColumnName: "metric",
      isPinMap: true,
    });

    expect(points).toEqual([
      [40, -80, 1],
      [40, -80, 1],
    ]);
    expect(warnings).toEqual([]);
  });

  it("should extend the bounds by one bin to the north/east for binned coordinates", () => {
    const { bounds } = getPoints({
      data: createMockDatasetData({
        cols: [
          createMockColumn({ name: "lat", binning_info: { bin_width: 2 } }),
          createMockColumn({ name: "lng", binning_info: { bin_width: 3 } }),
          createMockColumn({ name: "metric" }),
        ],
        rows: [[10, 20, 1]],
      }),
      latitudeColumnName: "lat",
      longitudeColumnName: "lng",
      metricColumnName: "metric",
    });

    expect([
      bounds.getSouth(),
      bounds.getWest(),
      bounds.getNorth(),
      bounds.getEast(),
    ]).toEqual([10, 20, 12, 23]);
  });
});

describe("PinMap", () => {
  const setup = ({
    isDashboard = false,
    token,
    card,
    data = createData(
      ["lat", "lng"],
      [
        [10, 20],
        [null, 30],
      ],
    ),
    settings = {
      "map.type": "pin",
      "map.pin_type": "markers",
      "map.latitude_column": "lat",
      "map.longitude_column": "lng",
    },
  }: {
    isDashboard?: boolean;
    token?: string;
    card?: Partial<Card>;
    data?: DatasetData;
    settings?: VisualizationSettings;
  } = {}) => {
    const onRender = jest.fn();

    const series = [
      createMockSingleSeries(
        card ?? {
          dataset_query: Lib.toJsQuery(
            Lib.createTestQuery(SAMPLE_PROVIDER, {
              stages: [{ source: { type: "table", id: ORDERS_ID } }],
            }),
          ),
        },
        { data },
      ),
    ];

    const props = createMockVisualizationProps({
      series,
      rawSeries: series,
      data: series[0].data,
      card: series[0].card,
      settings,
      isDashboard,
      height: 300,
      onRender,
    });

    const { rerender } = renderWithProviders(
      <PinMap {...props} token={token} />,
    );

    return { onRender, props, rerender };
  };

  beforeEach(() => {
    jest.spyOn(MetabaseSettings, "get").mockImplementation((key: string) => {
      if (key === "map-tile-server-url") {
        return "https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png";
      }
      return null;
    });
  });

  afterEach(() => {
    jest.restoreAllMocks();
  });

  it("should render the 'Set as default view' button with the PinMapUpdateButton class", () => {
    setup();

    const button = screen.getByRole("button", { name: "Set as default view" });
    expect(button).toHaveClass("PinMapUpdateButton");
  });

  it("should render the 'Draw box to filter' button outside dashboards", async () => {
    setup();

    const button = await screen.findByRole("button", {
      name: "Draw box to filter",
    });
    expect(button).toHaveClass("PinMapUpdateButton");
  });

  it("should report rows filtered out because of null coordinates through onRender", () => {
    const { onRender } = setup();

    expect(onRender).toHaveBeenCalledWith({
      warnings: ["We filtered out 1 row(s) containing null values."],
    });
  });

  it("should report the unaggregated data warning for grid maps with duplicated cells (metabase#69659)", () => {
    const { onRender } = setup({
      data: createMockDatasetData({
        cols: [
          createMockColumn({
            name: "lat",
            display_name: "Latitude",
            binning_info: { bin_width: 10 },
          }),
          createMockColumn({
            name: "lng",
            display_name: "Longitude",
            binning_info: { bin_width: 10 },
          }),
          createMockColumn({ name: "count", display_name: "Count" }),
        ],
        rows: [
          [40, -80, 1],
          [40, -80, 1],
        ],
      }),
      settings: {
        "map.type": "grid",
        "map.pin_type": "grid",
        "map.latitude_column": "lat",
        "map.longitude_column": "lng",
        "map.metric_column": "count",
      },
    });

    expect(onRender).toHaveBeenCalledWith({
      warnings: [
        '"Latitude", "Longitude" are unaggregated fields: if there is more than one row with the same values, their measure values will be summed.',
      ],
    });
  });

  it("should not render the 'Set as default view' button for static embedding", () => {
    setup({ token: "token" });

    expect(screen.queryByText("Set as default view")).not.toBeInTheDocument();
  });

  it("should not render either map button on dashboards outside editing", async () => {
    setup({ isDashboard: true });

    expect(await screen.findByText("OpenStreetMap")).toBeInTheDocument();
    expect(screen.queryByText("Set as default view")).not.toBeInTheDocument();
    expect(screen.queryByText("Draw box to filter")).not.toBeInTheDocument();
  });

  it("should toggle the filter button label when starting a box filter", async () => {
    setup();

    await userEvent.click(await screen.findByText("Draw box to filter"));

    expect(screen.getByText("Cancel filter")).toBeInTheDocument();
    expect(screen.queryByText("Draw box to filter")).not.toBeInTheDocument();
  });

  it("should clear the map instance when switching to a pin type with no renderer", async () => {
    const { props, rerender } = setup();

    expect(await screen.findByText("Draw box to filter")).toBeInTheDocument();

    rerender(
      <PinMap
        {...props}
        settings={{ ...props.settings, "map.pin_type": "heat" }}
      />,
    );

    expect(screen.queryByText("Draw box to filter")).not.toBeInTheDocument();
  });

  describe("saved native question", () => {
    const NATIVE_DATA = createMockDatasetData({
      cols: [
        createMockColumn({
          name: "LATITUDE",
          base_type: "type/Float",
          semantic_type: "type/Latitude",
        }),
        createMockColumn({
          name: "LONGITUDE",
          base_type: "type/Float",
          semantic_type: "type/Longitude",
        }),
      ],
      rows: [
        [40.71, -74.01],
        [34.05, -118.24],
      ],
    });

    const setupNativeMap = (mapType: "pin" | "grid") => {
      const card = createMockCard({
        id: 1,
        display: "map",
        dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
          query: "SELECT LATITUDE, LONGITUDE FROM PEOPLE ORDER BY ID LIMIT 10",
        }),
        visualization_settings: {
          "map.type": mapType,
          "map.latitude_column": "LATITUDE",
          "map.longitude_column": "LONGITUDE",
        },
      });
      const settings = getComputedSettingsForSeries([
        createMockSingleSeries(card, { data: NATIVE_DATA }),
      ]);
      return setup({ card, data: NATIVE_DATA, settings });
    };

    it("should allow a box filter on a pin map", async () => {
      setupNativeMap("pin");

      expect(
        await screen.findByRole("button", { name: "Draw box to filter" }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "Set as default view" }),
      ).toBeInTheDocument();
    });

    it("should not allow a box filter on a grid map", async () => {
      setupNativeMap("grid");

      expect(await screen.findByText("OpenStreetMap")).toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "Set as default view" }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Draw box to filter" }),
      ).not.toBeInTheDocument();
    });
  });

  it("should keep the zoom and the center after a resize (metabase#11211)", async () => {
    const clientWidth = jest
      .spyOn(HTMLElement.prototype, "clientWidth", "get")
      .mockReturnValue(800);
    jest
      .spyOn(HTMLElement.prototype, "clientHeight", "get")
      .mockReturnValue(600);
    const { props, rerender } = setup({
      data: createData(
        ["lat", "lng"],
        [
          [40, -100],
          [41, -98],
          [39, -103],
        ],
      ),
      settings: {
        "map.type": "pin",
        "map.pin_type": "markers",
        "map.latitude_column": "lat",
        "map.longitude_column": "lng",
        "map.center_latitude": 40,
        "map.center_longitude": -100,
        "map.zoom": 4,
      },
    });
    await screen.findByText("Draw box to filter");
    const getMarkerPosition = () => {
      // eslint-disable-next-line testing-library/no-node-access -- leaflet markers have no accessible name
      const marker = document.querySelectorAll<HTMLElement>(
        ".leaflet-marker-icon",
      )[1];
      return [marker.style.left, marker.style.top];
    };
    const positionAtSavedZoom = getMarkerPosition();

    const zoomIn = screen.getByRole("button", { name: "Zoom in" });
    Array.from({ length: 4 }).forEach(() => fireEvent.click(zoomIn));
    const positionAfterZoom = getMarkerPosition();
    expect(positionAfterZoom).not.toEqual(positionAtSavedZoom);

    clientWidth.mockReturnValue(801);
    rerender(<PinMap {...props} width={props.width + 1} />);

    expect(getMarkerPosition()).toEqual(positionAfterZoom);
  });
});
