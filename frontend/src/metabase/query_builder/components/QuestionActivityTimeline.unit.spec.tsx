import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { createMockMetadata } from "__support__/metadata";
import {
  setupRevisionsEndpoints,
  setupUsersEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  renderWithProviders,
  screen,
  waitForLoaderToBeRemoved,
} from "__support__/ui";
import Question from "metabase-lib/v1/Question";
import {
  createMockCard,
  createMockModerationReview,
  createMockTokenFeatures,
  createMockUserListResult,
} from "metabase-types/api/mocks";
import { createMockRevision } from "metabase-types/api/mocks/revision";

import { QuestionActivityTimeline } from "./QuestionActivityTimeline";

interface SetupOpts {
  canWrite: boolean;
  isSyncedContentOfficial?: boolean;
}

async function setup({ canWrite, isSyncedContentOfficial = false }: SetupOpts) {
  const question = new Question(
    createMockCard({
      can_write: canWrite,
      moderation_reviews: [createMockModerationReview()],
    }),
    createMockMetadata(),
  );

  setupRevisionsEndpoints([
    createMockRevision(),
    createMockRevision({ id: 2 }),
  ]);
  setupUsersEndpoints([createMockUserListResult()]);
  setupEnterpriseOnlyPlugin("content_verification");
  renderWithProviders(<QuestionActivityTimeline question={question} />, {
    storeInitialState: createMockState({
      settings: mockSettings({
        "token-features": createMockTokenFeatures({
          content_verification: true,
        }),
        "git-sync-enabled": isSyncedContentOfficial,
        "git-sync-mark-official": isSyncedContentOfficial,
      }),
    }),
  });
  await waitForLoaderToBeRemoved();
}

describe("QuestionActivityTimeline", () => {
  describe("when the user does not have perms to modify the question", () => {
    it("should not render revert action buttons", async () => {
      await setup({ canWrite: false });
      expect(() => screen.getByTestId("question-revert-button")).toThrow();
    });
  });

  describe("when the user does have perms to modify the question", () => {
    it("should render revert action buttons", async () => {
      await setup({ canWrite: true });
      expect(screen.getByTestId("question-revert-button")).toBeInTheDocument();
    });
  });

  it("should show verification events", async () => {
    await setup({ canWrite: true });
    expect(screen.getByText(/verified this/)).toBeInTheDocument();
  });

  it("should not show verification events when synced content is official", async () => {
    await setup({ canWrite: true, isSyncedContentOfficial: true });
    expect(screen.queryByText(/verified this/)).not.toBeInTheDocument();
  });
});
