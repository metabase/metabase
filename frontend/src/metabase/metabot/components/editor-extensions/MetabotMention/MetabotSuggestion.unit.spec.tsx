import userEvent from "@testing-library/user-event";
import type { Editor } from "@tiptap/core";
import { createRef } from "react";

import { setupDatabasesEndpoints } from "__support__/server-mocks";
import { act, renderWithProviders, screen, within } from "__support__/ui";
import type { BareSuggestionRendererRef } from "metabase/rich_text_editing/tiptap/extensions/suggestionRenderer";
import { createMockDatabase } from "metabase-types/api/mocks";

import { MetabotMentionSuggestion } from "./MetabotSuggestion";

const DATABASES = [
  createMockDatabase({ id: 1, name: "QA Postgres" }),
  createMockDatabase({ id: 2, name: "Sample Database" }),
];

type SetupOpts = { databases?: typeof DATABASES; query?: string };

const setup = ({ databases = DATABASES, query = "" }: SetupOpts = {}) => {
  const command = jest.fn();
  const ref = createRef<BareSuggestionRendererRef>();
  setupDatabasesEndpoints(databases);

  const renderSuggestion = (query: string) => (
    <MetabotMentionSuggestion
      ref={ref}
      items={[]}
      command={command}
      // The suggestion never reads the editor
      editor={{} as Editor}
      range={{ from: 0, to: 0 }}
      query={query}
    />
  );
  const { rerender } = renderWithProviders(renderSuggestion(query));

  const pressKey = (key: string) =>
    act(() => {
      ref.current?.onKeyDown({ event: new KeyboardEvent("keydown", { key }) });
    });

  return {
    command,
    pressKey,
    changeQuery: (query: string) => rerender(renderSuggestion(query)),
  };
};

const getDialog = () => screen.getByRole("dialog", { name: "Metabot dialog" });

const expectOnlyOptionActive = (name: string | RegExp) => {
  expect(within(getDialog()).getByRole("option", { name })).toHaveAttribute(
    "aria-selected",
    "true",
  );
  expect(
    within(getDialog())
      .getAllByRole("option")
      .filter((option) => option.getAttribute("aria-selected") === "true"),
  ).toHaveLength(1);
};

describe("MetabotMentionSuggestion", () => {
  it("selects the first new database when the filter changes without changing the count", async () => {
    const { changeQuery, command, pressKey } = setup({
      query: "sales",
      databases: ["Sales one", "Sales two", "Orders one", "Orders two"].map(
        (name, index) => createMockDatabase({ id: index + 1, name }),
      ),
    });
    await screen.findByRole("option", { name: /Sales two/ });
    pressKey("ArrowDown");
    expectOnlyOptionActive(/Sales two/);

    changeQuery("orders");
    await screen.findByRole("option", { name: /Orders one/ });
    expectOnlyOptionActive(/Orders one/);
    pressKey("Enter");
    expect(command).toHaveBeenCalledWith({ id: 3, model: "database" });
  });

  it("keeps exactly one database active while navigating with keyboard and mouse", async () => {
    const { pressKey } = setup();

    expect(
      await screen.findByRole("option", { name: /Sample Database/ }),
    ).toBeInTheDocument();
    expectOnlyOptionActive(/QA Postgres/);

    pressKey("ArrowDown");
    expectOnlyOptionActive(/Sample Database/);

    await userEvent.hover(screen.getByRole("option", { name: /QA Postgres/ }));
    expectOnlyOptionActive(/QA Postgres/);
  });
});
