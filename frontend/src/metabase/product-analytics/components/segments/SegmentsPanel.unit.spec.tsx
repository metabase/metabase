import userEvent from "@testing-library/user-event";

import { setupSegmentStoreEndpoints } from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import * as Urls from "metabase/urls";
import type { Segment, SegmentId } from "metabase-types/api";
import {
  createMockCollection,
  createMockSegment,
  createMockUser,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  SAMPLE_DB_ID,
  createOrdersTable,
} from "metabase-types/api/mocks/presets";

import { DISCOUNTED_ORDERS_SEGMENT, SEGMENTS_PROVIDER } from "../../test-utils";

import { SegmentsPanel } from "./SegmentsPanel";

const BIG_ORDERS_SEGMENT = createMockSegment({
  id: 2,
  table_id: ORDERS_ID,
  name: "Big orders",
  description: "",
});

const createSegments = (count: number): Segment[] =>
  Array.from({ length: count }, (_, index) =>
    createMockSegment({
      id: index + 10,
      table_id: ORDERS_ID,
      name: `Segment ${index + 1}`,
    }),
  );

type SetupOpts = {
  segments?: Segment[];
  isAdmin?: boolean;
  isTablePublished?: boolean;
  storedSegments?: Segment[];
};

const setup = ({
  segments = [DISCOUNTED_ORDERS_SEGMENT, BIG_ORDERS_SEGMENT],
  isAdmin = false,
  isTablePublished = false,
  storedSegments = segments,
}: SetupOpts = {}) => {
  const { requests } = setupSegmentStoreEndpoints(storedSegments);
  const onFilterBySegment = jest.fn<void, [SegmentId]>();
  const onClose = jest.fn<void, []>();
  const table = createOrdersTable({
    segments,
    collection: isTablePublished ? createMockCollection() : undefined,
  });

  renderWithProviders(
    <SegmentsPanel
      table={table}
      metadataProvider={SEGMENTS_PROVIDER}
      onFilterBySegment={onFilterBySegment}
      onClose={onClose}
    />,
    {
      withUndos: true,
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: isAdmin }),
      }),
    },
  );

  return { requests, onFilterBySegment, onClose };
};

const openSegmentMenu = async (segmentName: string) => {
  const row = screen.getByRole("listitem", { name: segmentName });
  await userEvent.click(
    within(row).getByRole("button", { name: "Segment actions" }),
  );
};

describe("SegmentsPanel", () => {
  it("lists the table's segments in a region named for them", () => {
    setup();

    const panel = screen.getByRole("region", { name: "Event segments" });
    expect(
      within(panel).getByRole("button", { name: "Discounted" }),
    ).toBeInTheDocument();
    expect(
      within(panel).getByRole("button", { name: "Big orders" }),
    ).toBeInTheDocument();
  });

  it("says when the table has no segments", () => {
    setup({ segments: [] });

    expect(
      screen.getByText("No segments defined on Orders yet."),
    ).toBeInTheDocument();
  });

  it("shows a segment's description and conditions when it's clicked, and hides them when it's clicked again", async () => {
    setup();
    const segmentButton = screen.getByRole("button", { name: "Discounted" });
    expect(segmentButton).toHaveAttribute("aria-expanded", "false");

    await userEvent.click(segmentButton);

    expect(segmentButton).toHaveAttribute("aria-expanded", "true");
    expect(screen.getByText("Orders with a discount")).toBeInTheDocument();
    expect(screen.getByTestId("filter-pill")).toHaveTextContent(
      "Discount is not empty",
    );

    await userEvent.click(segmentButton);

    expect(segmentButton).toHaveAttribute("aria-expanded", "false");
    expect(screen.queryByTestId("filter-pill")).not.toBeInTheDocument();
  });

  it("has no search box with fewer than 10 segments", () => {
    setup({ segments: createSegments(9) });

    expect(
      screen.queryByRole("textbox", { name: "Search segments" }),
    ).not.toBeInTheDocument();
  });

  it("searches segments by name once there are 10 of them", async () => {
    setup({ segments: createSegments(10) });

    await userEvent.type(
      screen.getByRole("textbox", { name: "Search segments" }),
      "segment 1",
    );

    expect(
      screen.getByRole("button", { name: "Segment 1" }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: "Segment 10" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Segment 2" }),
    ).not.toBeInTheDocument();
  });

  it("says when no segment matches the search", async () => {
    setup({ segments: createSegments(10) });

    await userEvent.type(
      screen.getByRole("textbox", { name: "Search segments" }),
      "purchases",
    );

    expect(
      screen.getByText("No segments match “purchases”."),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /^Segment/ }),
    ).not.toBeInTheDocument();
  });

  it("filters by a segment from its menu", async () => {
    const { onFilterBySegment } = setup();

    await openSegmentMenu("Big orders");
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Filter by this segment/ }),
    );

    expect(onFilterBySegment).toHaveBeenCalledTimes(1);
    expect(onFilterBySegment).toHaveBeenCalledWith(BIG_ORDERS_SEGMENT.id);
  });

  it("offers only filtering to someone who can't manage segments in Data Studio", async () => {
    setup({ isAdmin: false });

    await openSegmentMenu("Discounted");

    expect(
      await screen.findByRole("menuitem", { name: /Filter by this segment/ }),
    ).toBeInTheDocument();
    expect(screen.getAllByRole("menuitem")).toHaveLength(1);
  });

  it.each([
    ["an unpublished table", false],
    ["a published table", true],
  ])(
    "links someone who can manage segments to the segment in Data Studio, for %s",
    async (_description, isTablePublished) => {
      setup({ isAdmin: true, isTablePublished });
      const params = {
        databaseId: SAMPLE_DB_ID,
        schemaName: "PUBLIC",
        tableId: ORDERS_ID,
        segmentId: DISCOUNTED_ORDERS_SEGMENT.id,
      };

      await openSegmentMenu("Discounted");

      expect(
        await screen.findByRole("menuitem", { name: /Edit in Data Studio/ }),
      ).toHaveAttribute("href", Urls.dataStudioDataModelSegment(params));
      expect(
        screen.getByRole("menuitem", { name: /Revision history/ }),
      ).toHaveAttribute(
        "href",
        Urls.dataStudioDataModelSegmentRevisions(params),
      );
      expect(
        screen.getByRole("menuitem", { name: /Remove segment/ }),
      ).toBeInTheDocument();
    },
  );

  it("removes a segment once it's confirmed", async () => {
    const { requests } = setup({ isAdmin: true });

    await openSegmentMenu("Discounted");
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Remove segment/ }),
    );
    const dialog = await screen.findByRole("dialog");
    expect(
      within(dialog).getByText("This segment will be permanently removed."),
    ).toBeInTheDocument();
    expect(requests).toHaveLength(0);

    await userEvent.click(
      within(dialog).getByRole("button", { name: "Remove" }),
    );

    expect(await screen.findByText("Segment removed")).toBeInTheDocument();
    expect(requests).toEqual([
      {
        method: "PUT",
        url: `/api/segment/${DISCOUNTED_ORDERS_SEGMENT.id}`,
        body: expect.objectContaining({ archived: true }),
      },
    ]);
    await waitFor(() =>
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
    );
  });

  it("says when a segment can't be removed", async () => {
    setup({ isAdmin: true, storedSegments: [] });

    await openSegmentMenu("Discounted");
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Remove segment/ }),
    );
    await userEvent.click(
      within(await screen.findByRole("dialog")).getByRole("button", {
        name: "Remove",
      }),
    );

    expect(
      await screen.findByText("Failed to remove segment"),
    ).toBeInTheDocument();
  });

  it("closes", async () => {
    const { onClose } = setup();

    await userEvent.click(screen.getByRole("button", { name: "Close" }));

    expect(onClose).toHaveBeenCalledTimes(1);
  });
});
