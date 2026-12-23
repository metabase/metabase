import { screen, within } from "__support__/ui";
import { createMockSegment } from "metabase-types/api/mocks";

import { setup } from "./setup";

describe("SegmentList", () => {
  describe("default segment badge", () => {
    const segments = [
      createMockSegment({ id: 1, name: "High Value" }),
      createMockSegment({ id: 2, name: "Active Users" }),
    ];

    it("marks only the segment matching table.default_segment_id", () => {
      setup({ segments, table: { default_segment_id: 1 } });

      const highValueItem = screen.getByRole("listitem", {
        name: "High Value, default segment",
      });
      const activeUsersItem = screen.getByRole("listitem", {
        name: "Active Users",
      });

      expect(within(highValueItem).getByText("Default")).toBeInTheDocument();
      expect(
        within(activeUsersItem).queryByText("Default"),
      ).not.toBeInTheDocument();
    });

    it.each([null, 999])(
      "omits the Default badge when table.default_segment_id is %s",
      (defaultSegmentId) => {
        setup({ segments, table: { default_segment_id: defaultSegmentId } });

        expect(screen.queryByText("Default")).not.toBeInTheDocument();
      },
    );
  });
});
