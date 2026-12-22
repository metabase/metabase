import { createMockMetadata } from "__support__/metadata";
import { setupUserEndpoints } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import Question from "metabase-lib/v1/Question";
import type { ModerationReview, User } from "metabase-types/api";
import { createMockUser } from "metabase-types/api/mocks";

import { ModerationReviewTextForQuestion } from "./ModerationReviewText";

const moderator: User = createMockUser({ id: 1, common_name: "Foo" });
const currentUser: User = createMockUser({
  id: 2,
  common_name: "Bar",
  is_superuser: true,
});

const moderationReview: ModerationReview = {
  most_recent: true,
  status: "verified",
  moderator_id: 1,
  created_at: "1997-10-10T03:30:30",
  user: moderator,
};

describe("ModerationReviewText", () => {
  it("should show text concerning the given review", async () => {
    setupUserEndpoints(moderator);

    renderWithProviders(
      <ModerationReviewTextForQuestion
        question={
          new Question(
            {
              moderation_reviews: [moderationReview],
            },
            createMockMetadata(),
          )
        }
      />,
      {
        storeInitialState: {
          currentUser,
        },
      },
    );
    expect(await screen.findByText(/Foo verified this/)).toBeInTheDocument();
    expect(await screen.findByText(/years ago/)).toBeInTheDocument();
  });

  it("should not show text when synced content is official", async () => {
    setupUserEndpoints(moderator);

    renderWithProviders(
      <ModerationReviewTextForQuestion
        question={
          new Question(
            {
              moderation_reviews: [moderationReview],
            },
            createMockMetadata(),
          )
        }
      />,
      {
        storeInitialState: createMockState({
          currentUser,
          settings: mockSettings({
            "git-sync-enabled": true,
            "git-sync-mark-official": true,
          }),
        }),
      },
    );
    expect(screen.queryByText(/verified this/)).not.toBeInTheDocument();
  });
});
