import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import type { ModerationReview } from "metabase-types/api";
import {
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import {
  getModerationTimelineEvents,
  getRemovedReviewStatusIcon,
  getStatusIcon,
  getVisibleStatusIcon,
} from "./utils";

describe("moderation/utils (enterprise)", () => {
  beforeEach(() => {
    mockSettings({
      "token-features": createMockTokenFeatures({
        content_verification: true,
      }),
    });
    setupEnterpriseOnlyPlugin("content_verification");
  });

  describe("getModerationTimelineEvents", () => {
    it("should return the moderation timeline events", () => {
      const FooUser = createMockUser({
        common_name: "Foo",
        id: 1,
      });
      const BarUser = createMockUser({
        common_name: "Bar",
        id: 123,
      });

      const reviews: ModerationReview[] = [
        {
          status: "verified",
          created_at: "2018-01-01T00:00:00.000Z",
          moderator_id: 1,
          user: FooUser,
        },
        {
          status: null,
          created_at: "2018-01-02T00:00:00.000Z",
          moderator_id: 123,
          user: BarUser,
        },
      ];

      // If no current user is supplied, expect names to be replaced
      expect(
        getModerationTimelineEvents(reviews, null, {
          isSyncedContentOfficial: false,
        }),
      ).toEqual([
        {
          timestamp: reviews[0].created_at,
          icon: getStatusIcon("verified"),
          title: "A moderator verified this",
        },
        {
          timestamp: reviews[1].created_at,
          icon: getRemovedReviewStatusIcon(),
          title: "A moderator removed verification",
        },
      ]);

      // If a current user is supplied and they are an admin, expect names to be present
      expect(
        getModerationTimelineEvents(
          reviews,
          createMockUser({ is_superuser: true, id: 10 }),
          { isSyncedContentOfficial: false },
        ),
      ).toEqual([
        {
          timestamp: reviews[0].created_at,
          icon: getStatusIcon("verified"),
          title: "Foo verified this",
        },
        {
          timestamp: reviews[1].created_at,
          icon: getRemovedReviewStatusIcon(),
          title: "Bar removed verification",
        },
      ]);

      // If a current user is supplied, but they are not an admin, expect names to be replaced
      expect(
        getModerationTimelineEvents(
          reviews,
          createMockUser({ is_superuser: false, id: 10 }),
          { isSyncedContentOfficial: false },
        ),
      ).toEqual([
        {
          timestamp: reviews[0].created_at,
          icon: getStatusIcon("verified"),
          title: "A moderator verified this",
        },
        {
          timestamp: reviews[1].created_at,
          icon: getRemovedReviewStatusIcon(),
          title: "A moderator removed verification",
        },
      ]);
    });

    it("should return no events when synced content is official", () => {
      const reviews: ModerationReview[] = [
        {
          status: "verified",
          created_at: "2018-01-01T00:00:00.000Z",
          moderator_id: 1,
          user: createMockUser({ id: 1 }),
        },
      ];

      expect(
        getModerationTimelineEvents(reviews, null, {
          isSyncedContentOfficial: true,
        }),
      ).toEqual([]);
    });
  });

  describe("getVisibleStatusIcon", () => {
    it("returns verified icon while synced content is not official", () => {
      expect(
        getVisibleStatusIcon("verified", { isSyncedContentOfficial: false }),
      ).toMatchObject({ name: "verified" });
    });

    it("returns no icon while synced content is official", () => {
      expect(
        getVisibleStatusIcon("verified", { isSyncedContentOfficial: true }),
      ).toBeUndefined();
    });
  });
});
