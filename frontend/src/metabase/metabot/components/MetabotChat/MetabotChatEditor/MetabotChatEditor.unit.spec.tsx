import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterprisePlugins } from "__support__/enterprise";
import {
  setupCardEndpoints,
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
} from "__support__/server-mocks";
import { setupSearchEndpoints } from "__support__/server-mocks/search";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { mockGetBoundingClientRect, renderWithProviders } from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import type { SuggestionModel } from "metabase/rich_text_editing/tiptap/extensions/shared/types";
import {
  createMockCard,
  createMockCollection,
  createMockDatabase,
  createMockUser,
} from "metabase-types/api/mocks";
import { createMockSearchResult } from "metabase-types/api/mocks/search";

import { input } from "../../../tests/utils";

import { MetabotChatEditor } from "./MetabotChatEditor";

const defaultProps = {
  value: "",
  onChange: jest.fn(),
  onSubmit: jest.fn(),
  onStop: jest.fn(),
  suggestionConfig: {
    // Unjustified type cast. FIXME
    suggestionModels: [
      "table",
      "database",
      "card",
      "dashboard",
      "collection",
    ] as SuggestionModel[],
  },
};

// "fetch-mock" can accept an array, the types are incorrect
const asFetchMockModelParams = (models: string[]) =>
  // Unjustified type cast. FIXME
  models as unknown as string;

const setup = (
  props = {},
  {
    searchItems = [],
  }: { searchItems?: ReturnType<typeof createMockSearchResult>[] } = {},
) => {
  setupEnterprisePlugins();
  setupCardEndpoints(createMockCard({ id: 123, name: "Test Model" }));
  setupDatabasesEndpoints([createMockDatabase({ id: 1, name: "DB 1" })], {
    "can-query": true,
  });
  setupCollectionByIdEndpoint({
    collections: [createMockCollection(ROOT_COLLECTION)],
  });
  setupSearchEndpoints(searchItems);
  const settings = mockSettings({ "site-url": "http://localhost:3000" });

  return renderWithProviders(
    <MetabotChatEditor {...defaultProps} {...props} />,
    {
      storeInitialState: createMockState({
        settings,
        currentUser: createMockUser(),
      }),
    },
  );
};

const getPopup = () => screen.findByTestId("mini-picker");

describe("MetabotChatEditor", () => {
  it("should convert text value to formatted tiptap", async () => {
    setup({ value: "[Test Model](metabase://model/123)" });

    const editor = await screen.findByTestId("metabot-chat-input");
    await waitFor(() => expect(editor).toHaveTextContent("Test Model"));
  });

  it("should emit onChange events with properly serialized content", async () => {
    const onChange = jest.fn();
    setup({ onChange });

    await userEvent.type(await input(), "Hello world");

    expect(onChange).toHaveBeenCalledWith("Hello world");
  });

  it("should emit onSubmit events with properly serialized content", async () => {
    const onSubmit = jest.fn();
    setup({ onSubmit });

    await userEvent.type(await input(), "Hello world{Enter}");

    expect(onSubmit).toHaveBeenCalled();
  });

  it("should support @mentions", async () => {
    setup();

    await userEvent.type(await input(), "@");

    expect(await getPopup()).toBeInTheDocument();
  });

  it("should show browse all when @ is typed", async () => {
    setup();

    await userEvent.type(await input(), "@");

    const popup = await getPopup();
    expect(popup).toBeInTheDocument();
    expect(await screen.findByText("Browse all")).toBeInTheDocument();
  });

  it("should query search endpoint when typing mention query", async () => {
    setup(
      {},
      {
        searchItems: [
          createMockSearchResult({
            id: 1234,
            name: "Sample card",
            model: "card",
          }),
        ],
      },
    );

    await userEvent.type(await input(), "@sample");

    await waitFor(() => {
      expect(
        fetchMock.callHistory.called("path:/api/search", {
          query: { q: "sample" },
        }),
      ).toBeTruthy();
    });
  });

  it("should search all models if @mention input doesn't match any search model name", async () => {
    setup(
      {},
      {
        searchItems: [
          createMockSearchResult({ id: 1, name: "Test Card", model: "card" }),
          createMockSearchResult({
            id: 2,
            name: "Test Dashboard",
            model: "dashboard",
          }),
          createMockSearchResult({
            id: 3,
            name: "Test Collection",
            model: "collection",
          }),
        ],
      },
    );

    await userEvent.type(await input(), "@test");

    await waitFor(() =>
      expect(
        fetchMock.callHistory.calls("path:/api/search").length,
      ).toBeGreaterThan(0),
    );

    await waitFor(() => {
      expect(
        fetchMock.callHistory.called("path:/api/search", {
          query: {
            q: "test",
            models: asFetchMockModelParams([
              "table",
              "database",
              "card",
              "dashboard",
              "collection",
            ]),
          },
        }),
      ).toBeTruthy();
    });
  });

  it("requests search with allowed models for @mentions", async () => {
    setup(
      {},
      {
        searchItems: [
          createMockSearchResult({ id: 1, name: "Test card", model: "card" }),
        ],
      },
    );

    await userEvent.type(await input(), "@test");

    await waitFor(() => {
      expect(
        fetchMock.callHistory.called("path:/api/search", {
          query: {
            q: "test",
            models: asFetchMockModelParams([
              "table",
              "database",
              "card",
              "dashboard",
              "collection",
            ]),
          },
        }),
      ).toBeTruthy();
    });
  });

  it("can mention a database found by search", async () => {
    mockGetBoundingClientRect();
    const onChange = jest.fn();
    setup(
      { onChange },
      {
        searchItems: [
          createMockSearchResult({ id: 1, name: "DB 1", model: "database" }),
        ],
      },
    );

    await userEvent.type(await input(), "@DB");
    await userEvent.click(await screen.findByText("DB 1"));

    expect(onChange).toHaveBeenLastCalledWith("[DB 1](metabase://database/1)");
  });

  it("can mention a database picked in the browse all modal", async () => {
    mockGetBoundingClientRect();
    setupRecentViewsAndSelectionsEndpoints([], ["selections"]);
    const onChange = jest.fn();
    setup({ onChange });

    await userEvent.type(await input(), "@");
    await userEvent.click(await screen.findByText("Browse all"));
    await userEvent.click(await screen.findByText("Databases"));
    await userEvent.click(await screen.findByRole("link", { name: /DB 1/ }));
    await userEvent.click(
      await screen.findByTestId("entity-picker-select-button"),
    );

    expect(onChange).toHaveBeenLastCalledWith("[DB 1](metabase://database/1)");
  });

  it("should handle paste events with metabase protocol links", async () => {
    const onChange = jest.fn();
    setup({ onChange });
    (await input()).focus();

    await userEvent.paste("[Test Model](metabase://model/123)");

    expect(await screen.findByText("Test Model")).toBeInTheDocument();
    expect(
      screen.queryByText("[Test Model](metabase://model/123)"),
    ).not.toBeInTheDocument();
  });

  it("should move focus to the input when the stop button hides after a response ends", async () => {
    const { rerender } = setup({ isResponding: true });
    const stopButton = await screen.findByRole("button", {
      name: "Stop generating",
    });
    stopButton.focus();

    rerender(<MetabotChatEditor {...defaultProps} isResponding={false} />);

    const editor = await input();
    await waitFor(() => expect(editor).toHaveFocus());
  });

  it("should clear editor after submit", async () => {
    const onChange = jest.fn();
    const onSubmit = jest.fn();
    setup({ value: "", onChange, onSubmit });

    await userEvent.type(await input(), "Hello world{Enter}");

    expect(onSubmit).toHaveBeenCalled();
    expect(onChange).toHaveBeenCalledWith("Hello world");
  });
});
