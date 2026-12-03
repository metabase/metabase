import fetchMock from "fetch-mock";

import { setupCollectionItemsEndpoint } from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import type { OnFileUpload } from "metabase/common/collections/types";
import { UploadMode } from "metabase/redux/store/upload";
import { defer } from "metabase/utils/promise";
import type { ListCollectionItemsResponse } from "metabase-types/api";
import { createMockCollectionItem } from "metabase-types/api/mocks";

import { ModelUploadModal } from "./ModelUploadModal";

it("does not auto-upload into a new collection before checking its selectable models", async () => {
  setupCollectionItemsEndpoint({ collection: { id: 7 }, collectionItems: [] });
  const destinationItems = defer<ListCollectionItemsResponse>();
  const destinationUrl = "path:/api/collection/8/items";
  fetchMock.get(destinationUrl, () => destinationItems.promise);
  const onUpload = jest.fn<void, Parameters<OnFileUpload>>();
  const onClose = jest.fn<void, []>();
  const { rerender } = renderWithProviders(
    <ModelUploadModal
      opened
      collectionId={7}
      onUpload={onUpload}
      onClose={onClose}
    />,
  );
  await waitFor(() =>
    expect(onUpload).toHaveBeenCalledWith({
      collectionId: 7,
      uploadMode: UploadMode.create,
    }),
  );
  rerender(
    <ModelUploadModal
      opened={false}
      collectionId={7}
      onUpload={onUpload}
      onClose={onClose}
    />,
  );

  rerender(
    <ModelUploadModal
      opened
      collectionId={8}
      onUpload={onUpload}
      onClose={onClose}
    />,
  );
  try {
    await waitFor(() =>
      expect(fetchMock.callHistory.calls(destinationUrl)).toHaveLength(1),
    );
    expect(onUpload).toHaveBeenCalledTimes(1);
  } finally {
    destinationItems.resolve({
      data: [
        createMockCollectionItem({
          id: 31,
          name: "Orders model",
          model: "dataset",
          based_on_upload: 11,
        }),
      ],
      models: ["dataset"],
      total: 1,
      limit: null,
      offset: null,
    });
  }
  expect(
    await screen.findByRole("dialog", { name: "Select upload destination" }),
  ).toBeInTheDocument();
  expect(onUpload).toHaveBeenCalledTimes(1);
});
