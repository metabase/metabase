import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterprisePlugins } from "__support__/enterprise";
import { setupMetabotGenerateContentEndpoint } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  act,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import {
  DEFAULT_EDITOR_HOST,
  EditorHostProvider,
} from "metabase/rich_text_editing/tiptap/EditorHost";
import { defer } from "metabase/utils/promise";
import type { MetabotGenerateContentResponse } from "metabase-types/api";
import {
  createMockCard,
  createMockTokenFeatures,
  createMockUserMetabotPermissions,
} from "metabase-types/api/mocks";

import { MetabotComponent } from "./MetabotEmbed";
import {
  createMockExtension,
  createMockNodeViewProps,
  createMockProseMirrorNode,
} from "./__support__/node-view-mocks";

describe("MetabotEmbed", () => {
  const defaultProps = createMockNodeViewProps({
    node: createMockProseMirrorNode({
      textContent: "Test prompt",
      content: { content: [] },
    }),
    extension: createMockExtension({
      options: {
        serializePrompt: jest.fn(),
      },
    }),
  });

  beforeEach(() => {
    jest.clearAllMocks();
    fetchMock.get(
      "path:/api/metabot/permissions/user-permissions",
      createMockUserMetabotPermissions(),
    );
    mockSettings({
      "token-features": createMockTokenFeatures({ ai_controls: true }),
    });
    setupEnterprisePlugins();
  });

  describe("when metabot is disabled", () => {
    it("should show disabled button with tooltip", async () => {
      renderWithProviders(<MetabotComponent {...defaultProps} />, {
        storeInitialState: createMockState({
          settings: mockSettings({
            "metabot-enabled?": false,
          }),
        }),
      });

      const runButton = screen.getByRole("button", { name: /run/i });
      expect(runButton).toBeDisabled();

      await userEvent.hover(runButton);
      const tooltip = await screen.findByRole("tooltip");
      expect(
        within(tooltip).getByText("Metabot is disabled"),
      ).toBeInTheDocument();
    });
  });

  describe("when metabot is enabled", () => {
    it("does not insert a chart if the metabot block is removed during metadata loading", async () => {
      const pendingMetadata = defer<void>();
      const requestStarted = defer<void>();
      const props = createMockNodeViewProps({
        node: createMockProseMirrorNode({ textContent: "Build a chart" }),
      });
      const insertContentAt = jest.spyOn(
        props.editor.commands,
        "insertContentAt",
      );
      setupMetabotGenerateContentEndpoint({
        draft_card: {
          ...createMockCard({ name: "Generated chart" }),
          database_id: 1,
        },
        description: "Generated chart description",
        error: null,
      });

      const host = {
        ...DEFAULT_EDITOR_HOST,
        actions: {
          ...DEFAULT_EDITOR_HOST.actions,
          loadMetadataForDocumentCard: () => () => {
            requestStarted.resolve();
            return pendingMetadata.promise;
          },
        },
      };
      const { rerender } = renderWithProviders(
        <EditorHostProvider value={host}>
          <MetabotComponent {...props} />
        </EditorHostProvider>,
        {
          storeInitialState: createMockState({
            settings: mockSettings({
              "metabot-enabled?": true,
              "llm-metabot-configured?": true,
            }),
          }),
        },
      );
      const runButton = screen.getByRole("button", { name: /run/i });
      await waitFor(() => expect(runButton).toBeEnabled());

      await userEvent.click(runButton);
      await requestStarted.promise;
      rerender(<p>Block removed</p>);

      await act(async () => pendingMetadata.resolve());

      expect(insertContentAt).not.toHaveBeenCalled();
    });

    it("runs the same prompt independently in separate blocks", async () => {
      const firstResponse = defer<MetabotGenerateContentResponse>();
      const response: MetabotGenerateContentResponse = {
        draft_card: {
          ...createMockCard({ name: "Generated chart" }),
          database_id: 1,
        },
        description: "Generated chart description",
        error: null,
      };
      let useFirstResponse = true;
      setupMetabotGenerateContentEndpoint(() => {
        if (useFirstResponse) {
          useFirstResponse = false;
          return firstResponse.promise;
        }
        return response;
      });
      const node = createMockProseMirrorNode({ textContent: "Build a chart" });
      const first = createMockNodeViewProps({ node });
      const second = createMockNodeViewProps({ node });
      const insertSecondChart = jest.spyOn(
        second.editor.commands,
        "insertContentAt",
      );

      try {
        const { rerender } = renderWithProviders(
          <>
            <MetabotComponent key="first" {...first} />
            <MetabotComponent key="second" {...second} />
          </>,
          {
            storeInitialState: createMockState({
              settings: mockSettings({
                "metabot-enabled?": true,
                "llm-metabot-configured?": true,
              }),
            }),
          },
        );

        const [runFirst, runSecond] = screen.getAllByRole("button", {
          name: /run/i,
        });
        await waitFor(() => expect(runFirst).toBeEnabled());
        await userEvent.click(runFirst);
        await userEvent.click(runSecond);
        rerender(<MetabotComponent key="second" {...second} />);

        await waitFor(() => expect(insertSecondChart).toHaveBeenCalledTimes(1));
      } finally {
        firstResponse.resolve(response);
      }
    });

    it("should show enabled button without tooltip", async () => {
      renderWithProviders(<MetabotComponent {...defaultProps} />, {
        storeInitialState: createMockState({
          settings: mockSettings({
            "metabot-enabled?": true,
            "llm-metabot-configured?": true,
          }),
        }),
      });

      const runButton = screen.getByRole("button", { name: /run/i });
      await waitFor(() => expect(runButton).toBeEnabled());

      await userEvent.hover(runButton);
      expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
    });
  });
});
