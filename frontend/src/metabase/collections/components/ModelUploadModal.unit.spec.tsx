import userEvent from "@testing-library/user-event";

import { setupCollectionItemsEndpoint } from "__support__/server-mocks";
import { renderWithProviders, screen, within } from "__support__/ui";
import type { OnFileUpload } from "metabase/common/collections/types";
import { UploadMode } from "metabase/redux/store/upload";
import type { CollectionItem } from "metabase-types/api";
import {
  createMockCollection,
  createMockCollectionItem,
} from "metabase-types/api/mocks";

import { ModelUploadModal } from "./ModelUploadModal";

const COLLECTION = createMockCollection({ id: 7, name: "Uploads" });

interface SetupOpts {
  collectionItems: CollectionItem[];
}

const setup = async ({ collectionItems }: SetupOpts) => {
  setupCollectionItemsEndpoint({ collection: COLLECTION, collectionItems });
  const onUpload = jest.fn<
    ReturnType<OnFileUpload>,
    Parameters<OnFileUpload>
  >();
  const onClose = jest.fn<void, []>();

  renderWithProviders(
    <ModelUploadModal
      opened
      collectionId={COLLECTION.id}
      onUpload={onUpload}
      onClose={onClose}
    />,
  );

  expect(
    await screen.findByText("Select upload destination"),
  ).toBeInTheDocument();

  return { onUpload };
};

const appendToFirstListedUpload = async () => {
  await userEvent.click(screen.getByText("Append to a previous upload"));
  await userEvent.click(
    screen.getByPlaceholderText("Select a previous upload"),
  );
  const [firstOption] = within(await screen.findByRole("listbox")).getAllByRole(
    "option",
  );
  await userEvent.click(firstOption);
  await userEvent.click(screen.getByRole("button", { name: "Append data" }));
};

describe("ModelUploadModal", () => {
  it("lets the user append to an upload when two cards in the collection are over distinct upload tables", async () => {
    const { onUpload } = await setup({
      collectionItems: [
        createMockCollectionItem({
          id: 21,
          name: "Dog Breeds",
          model: "card",
          based_on_upload: 300,
        }),
        createMockCollectionItem({
          id: 22,
          name: "Cat Breeds",
          model: "card",
          based_on_upload: 301,
        }),
      ],
    });

    await appendToFirstListedUpload();

    expect(onUpload).toHaveBeenCalledWith(
      expect.objectContaining({ tableId: 300, uploadMode: UploadMode.append }),
    );
  });

  it("lets the user append to an upload when two cards in the collection are over the same upload table", async () => {
    const { onUpload } = await setup({
      collectionItems: [
        createMockCollectionItem({
          id: 21,
          name: "Dog Breeds",
          model: "card",
          based_on_upload: 300,
        }),
        createMockCollectionItem({
          id: 22,
          name: "Dog Breeds filtered",
          model: "card",
          based_on_upload: 300,
        }),
      ],
    });

    await appendToFirstListedUpload();

    expect(onUpload).toHaveBeenCalledWith(
      expect.objectContaining({ tableId: 300, uploadMode: UploadMode.append }),
    );
  });
});
