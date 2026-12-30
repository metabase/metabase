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

import { LeafletTilePinMap } from "./LeafletTilePinMap";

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

function setupPreviewFrame() {
  jest.mocked(isEmbeddingSdk).mockReturnValue(true);
  jest.mocked(isWithinIframe).mockReturnValue(true);
  jest.mocked(isDataApp).mockReturnValue(false);
  jest.mocked(isEmbeddingPermissionPreview).mockReturnValue(true);
}

describe("LeafletTilePinMap tiles", () => {
  const TILE_COORDS = Object.assign(new L.Point(1, 2), { z: 3 });

  afterEach(() => {
    reinitializeRequestHandlers();
    fetchMock.removeRoutes().clearHistory();
  });

  function renderMap() {
    const mapRef = createRef<LeafletTilePinMap>();
    type Props = ComponentProps<typeof LeafletTilePinMap>;
    const props: Props = {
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
      buildQuestion: jest.fn<
        ReturnType<Props["buildQuestion"]>,
        Parameters<Props["buildQuestion"]>
      >(),
      onMapCenterChange: jest.fn<void, [number, number]>(),
      onMapZoomChange: jest.fn<void, [number]>(),
      onRenderError: jest.fn<void, [unknown?]>(),
      onFiltering: jest.fn<void, [boolean]>(),
    };

    render(<LeafletTilePinMap {...props} ref={mapRef} />);

    return mapRef;
  }

  it("loads a tile with fetch, carrying the API client's request headers, in the Preview access frame", async () => {
    PLUGIN_API.onBeforeRequestHandlers.setEmbeddingRequestAuthHeaders =
      async () => ({ headers: { "X-Metabase-Preview-Token": "mbpv_tile" } });
    setupPreviewFrame();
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
