import { setupEnterprisePlugins } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import type { EntityModerationIconProps } from "metabase/plugins";
import {
  createMockModerationReview,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { EntityModerationIcon } from "./EntityModerationIcon";

const setup = (props: EntityModerationIconProps) => {
  const storeInitialState = createMockState({
    settings: mockSettings({
      "token-features": createMockTokenFeatures({
        content_verification: true,
      }),
    }),
  });

  setupEnterprisePlugins();

  renderWithProviders(<EntityModerationIcon {...props} />, {
    storeInitialState,
  });
};

describe("EntityModerationIcon", () => {
  it("hides verified icon when synced content is official", () => {
    setupEnterprisePlugins();
    renderWithProviders(
      <EntityModerationIcon
        moderationReviews={[createMockModerationReview()]}
      />,
      {
        storeInitialState: createMockState({
          settings: mockSettings({
            "token-features": createMockTokenFeatures({
              content_verification: true,
            }),
            "git-sync-enabled": true,
            "git-sync-mark-official": true,
          }),
        }),
      },
    );

    expect(
      screen.queryByRole("img", { name: /verified/ }),
    ).not.toBeInTheDocument();
  });

  describe("questions", () => {
    it("verified question", () => {
      setup({
        moderationReviews: [createMockModerationReview()],
      });

      expect(screen.getByRole("img", { name: /verified/ })).toBeInTheDocument();
    });

    it("not verified question", () => {
      setup({
        moderationReviews: [
          createMockModerationReview({
            status: null,
          }),
        ],
      });

      expect(
        screen.queryByRole("img", { name: /verified/ }),
      ).not.toBeInTheDocument();
    });
  });

  describe("dashboards", () => {
    it("verified dashboard", () => {
      setup({
        moderationReviews: [createMockModerationReview()],
      });

      expect(screen.getByRole("img", { name: /verified/ })).toBeInTheDocument();
    });

    it("not verified dashboard", () => {
      setup({
        moderationReviews: [
          createMockModerationReview({
            status: null,
          }),
        ],
      });

      expect(
        screen.queryByRole("img", { name: /verified/ }),
      ).not.toBeInTheDocument();
    });
  });
});
