import { createMockHttpAction } from "metabase-types/api/mocks";

import { decorateHttpActionRow } from "./decorate-http-action-row";

describe("decorateHttpActionRow", () => {
  it("shows an HTTP action unlocked", () => {
    expect(decorateHttpActionRow(createMockHttpAction()).isLocked).toBe(false);
  });

  it("shows no badge for an OK action", () => {
    expect(
      decorateHttpActionRow(
        createMockHttpAction({ status: { status: "ok", reasons: [] } }),
      ).badge,
    ).toBeNull();
  });
});
