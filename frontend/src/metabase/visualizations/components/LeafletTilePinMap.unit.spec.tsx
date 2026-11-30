import fetchMock from "fetch-mock";
import L from "leaflet";
import type { ComponentProps } from "react";
import { createRef } from "react";

import { render, waitFor } from "__support__/ui";
import { PLUGIN_API, reinitializeRequestHandlers } from "metabase/api/client";
import type * as SdkConfig from "metabase/embedding-sdk/config";
import {
  isDataApp,
  isEmbeddingPermissionPreview,
  isEmbeddingSdk,
} from "metabase/embedding-sdk/config";
import type * as IframeUtils from "metabase/utils/iframe";
import { isWithinIframe } from "metabase/utils/iframe";
import {
  createMockColumn,
  createMockSingleSeries,
} from "metabase-types/api/mocks";

import {
  LeafletTilePinMap,
  shouldLoadTilesWithFetch,
} from "./LeafletTilePinMap";

jest.mock("metabase/embedding-sdk/config", () => ({
  ...jest.requireActual<typeof SdkConfig>("metabase/embedding-sdk/config"),
  isDataApp: jest.fn<boolean, []>(),
  isEmbeddingPermissionPreview: jest.fn<boolean, []>(),
  isEmbeddingSdk: jest.fn<boolean, []>(),
}));

jest.mock("metabase/utils/iframe", () => ({
  ...jest.requireActual<typeof IframeUtils>("metabase/utils/iframe"),
  isWithinIframe: jest.fn<boolean, []>(),
}));

type SetupOpts = {
  sdk: boolean;
  iframe: boolean;
  dataApp: boolean;
  permissionPreview?: boolean;
};

const setup = ({
  sdk,
  iframe,
  dataApp,
  permissionPreview = false,
}: SetupOpts) => {
  jest.mocked(isEmbeddingSdk).mockReturnValue(sdk);
  jest.mocked(isWithinIframe).mockReturnValue(iframe);
  jest.mocked(isDataApp).mockReturnValue(dataApp);
  jest.mocked(isEmbeddingPermissionPreview).mockReturnValue(permissionPreview);
};

describe("shouldLoadTilesWithFetch", () => {
  it("loads tiles with fetch in the SDK on the host page", () => {
    setup({ sdk: true, iframe: false, dataApp: false });
    expect(shouldLoadTilesWithFetch()).toBe(true);
  });

  it("loads tiles as plain images in Embed JS, the SDK inside an iframe", () => {
    setup({ sdk: true, iframe: true, dataApp: false });
    expect(shouldLoadTilesWithFetch()).toBe(false);
  });

  it("loads tiles with fetch in a data app's iframe, where only fetch reaches the page that shows it", () => {
    setup({ sdk: true, iframe: true, dataApp: true });
    expect(shouldLoadTilesWithFetch()).toBe(true);
  });

  it("loads tiles with fetch in the Preview access frame, so they run as the previewed person", () => {
    setup({ sdk: true, iframe: true, dataApp: false, permissionPreview: true });
    expect(shouldLoadTilesWithFetch()).toBe(true);
  });

  it("loads tiles as plain images outside the SDK", () => {
    setup({ sdk: false, iframe: false, dataApp: false });
    expect(shouldLoadTilesWithFetch()).toBe(false);
  });
});

describe("LeafletTilePinMap tiles", () => {
  const TILE_COORDS = Object.assign(new L.Point(1, 2), { z: 3 });

  afterEach(() => {
    reinitializeRequestHandlers();
    fetchMock.removeRoutes().clearHistory();
  });

  function renderMap() {
    const mapRef = createRef<LeafletTilePinMap>();
    const props: ComponentProps<typeof LeafletTilePinMap> = {
      bounds: L.latLngBounds([0, 0], [1, 1]),
      settings: {
        "map.latitude_column": "LATITUDE",
        "map.longitude_column": "LONGITUDE",
      },
      series: [
        createMockSingleSeries(
          { id: 7 },
          {
            data: {
              cols: [
                createMockColumn({
                  name: "LATITUDE",
                  field_ref: ["field", 1, null],
                }),
                createMockColumn({
                  name: "LONGITUDE",
                  field_ref: ["field", 2, null],
                }),
              ],
              rows: [[1, 1]],
            },
          },
        ),
      ],
      buildQuestion: jest.fn(),
      onMapCenterChange: jest.fn(),
      onMapZoomChange: jest.fn(),
      onRenderError: jest.fn(),
      onFiltering: jest.fn(),
    };

    render(<LeafletTilePinMap {...props} ref={mapRef} />);

    return mapRef;
  }

  it("loads a tile with fetch, carrying the API client's request headers, in the Preview access frame", async () => {
    PLUGIN_API.onBeforeRequestHandlers.setEmbeddingRequestAuthHeaders =
      async () => ({ headers: { "X-Metabase-Preview-Token": "mbpv_tile" } });
    setup({ sdk: true, iframe: true, dataApp: false, permissionPreview: true });
    const tileLayer = renderMap().current?.pinTileLayer;
    const tilePath = getTilePath(tileLayer);
    fetchMock.get(`path:${tilePath}`, { body: "" });

    createTile(tileLayer);

    await waitFor(() =>
      expect(fetchMock.callHistory.called(`path:${tilePath}`)).toBe(true),
    );
    expect(
      fetchMock.callHistory.lastCall(`path:${tilePath}`)?.options.headers,
    ).toMatchObject({ "x-metabase-preview-token": "mbpv_tile" });
  });

  function createTile(tileLayer: L.TileLayer | null | undefined) {
    // Leaflet's types make `createTile` protected, but Leaflet calls it for every tile and the map swaps it on the instance
    const layer = tileLayer as unknown as {
      createTile: (coords: L.Coords) => HTMLElement;
    };

    return layer.createTile(TILE_COORDS);
  }

  function getTilePath(tileLayer: L.TileLayer | null | undefined) {
    return new URL(tileLayer?.getTileUrl(TILE_COORDS) ?? "", "http://localhost")
      .pathname;
  }
});
