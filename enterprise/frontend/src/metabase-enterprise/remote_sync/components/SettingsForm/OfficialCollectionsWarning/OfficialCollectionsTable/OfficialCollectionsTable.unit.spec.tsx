import userEvent from "@testing-library/user-event";

import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
} from "__support__/ui";
import { createMockCollection } from "metabase-types/api/mocks";

import { OfficialCollectionsTable } from "./OfficialCollectionsTable";

const TITLE = "Collections";

const OFFICIAL_COLLECTION = createMockCollection({
  id: 1,
  name: "Sales",
  authority_level: "official",
});

function setup() {
  mockGetBoundingClientRect();
  renderWithProviders(
    <OfficialCollectionsTable
      title={TITLE}
      collections={[OFFICIAL_COLLECTION]}
    />,
    {
      storeInitialState: createMockState({
        settings: mockSettings({
          "remote-sync-enabled": true,
          "remote-sync-type": "read-only",
        }),
      }),
    },
  );
}

describe("OfficialCollectionsTable", () => {
  it("renders tooltip of disabled menu item outside table", async () => {
    setup();
    const table = screen.getByRole("treegrid", { name: TITLE });

    await userEvent.click(
      screen.getByRole("button", { name: "Sales options" }),
    );
    await userEvent.hover(
      screen.getByRole("menuitem", { name: /Remove Official badge/ }),
    );
    const tooltip = await screen.findByRole("tooltip");

    expect(tooltip).toHaveTextContent(
      "Official badges can't be removed while synced content is read-only here",
    );
    expect(table).not.toContainElement(screen.getByRole("menu"));
    expect(table).not.toContainElement(tooltip);
  });
});
