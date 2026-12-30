import userEvent from "@testing-library/user-event";

import { fireEvent, renderWithProviders, screen, within } from "__support__/ui";
import type {
  CreateGlossaryRequest,
  UpdateGlossaryRequest,
} from "metabase/api";
import { defer } from "metabase/utils/promise";
import type { GlossaryItem } from "metabase-types/api";

import { GlossaryTable } from "./GlossaryTable";

// The API returns more than the editable fields, and none of the extras belong in a request body
const SERVER_FIELDS = {
  created_at: "2026-11-03T12:00:00Z",
  creator_id: 1,
};

function makeItem(overrides: Partial<GlossaryItem> = {}): GlossaryItem {
  return {
    id: overrides.id ?? 1,
    term: overrides.term ?? "Alpha",
    definition: overrides.definition ?? "First",
    ...SERVER_FIELDS,
  };
}

type SetupOpts = {
  glossary?: GlossaryItem[];
  readOnly?: boolean;
  isLoading?: boolean;
  createResult?: Promise<boolean>;
};

function setup({
  glossary = [],
  readOnly = false,
  isLoading = false,
  createResult = Promise.resolve(true),
}: SetupOpts = {}) {
  const onCreate = jest
    .fn<Promise<boolean>, [CreateGlossaryRequest]>()
    .mockReturnValue(createResult);
  const onEdit = jest.fn<void, [UpdateGlossaryRequest]>();
  const onDelete = jest
    .fn<Promise<void>, [GlossaryItem["id"]]>()
    .mockResolvedValue(undefined);
  renderWithProviders(
    <>
      <GlossaryTable
        glossary={glossary}
        readOnly={readOnly}
        isLoading={isLoading}
        onCreate={onCreate}
        onEdit={onEdit}
        onDelete={onDelete}
      />
      <button>Outside</button>
    </>,
  );
  return { onCreate, onEdit, onDelete };
}

function getDataRows() {
  return within(screen.getByRole("table")).getAllByRole("row").slice(1);
}

function getFields(row: HTMLElement) {
  return {
    term: within(row).getByRole("textbox", { name: "Term" }),
    definition: within(row).getByRole("textbox", { name: "Definition" }),
  };
}

function getValue(field: HTMLElement) {
  return field instanceof HTMLTextAreaElement ? field.value : null;
}

function getFieldsByTerm(term: string) {
  const row = getDataRows().find(
    (row) => getValue(getFields(row).term) === term,
  );
  if (!row) {
    throw new Error(`No row for term ${term}`);
  }
  return getFields(row);
}

function getTermValues() {
  return getDataRows().map((row) => getValue(getFields(row).term));
}

// An empty glossary offers the button in its empty state too; the first one is the toolbar's
const clickNewTerm = () =>
  userEvent.click(screen.getAllByRole("button", { name: /new term/i })[0]);
const getNewTermField = () => screen.getByPlaceholderText("Boat");
const getNewDefinitionField = () =>
  screen.getByPlaceholderText(/a small vessel/i);
const queryDuplicateWarning = () =>
  screen.queryByText("This term already exists in the Glossary");

describe("GlossaryTable", () => {
  describe("empty state", () => {
    it("replaces the table when there are no terms", () => {
      setup();

      const emptyState = screen.getByTestId("entity-empty-state");
      expect(within(emptyState).getByText("No terms yet")).toBeInTheDocument();
      expect(
        within(emptyState).getByText(
          "Define terms to help your team and Metabot understand your data.",
        ),
      ).toBeInTheDocument();
      expect(screen.queryByRole("table")).not.toBeInTheDocument();
    });

    it("opens the new term row from its button and comes back when the row is discarded", async () => {
      setup();

      await userEvent.click(
        within(screen.getByTestId("entity-empty-state")).getByRole("button", {
          name: "New term",
        }),
      );

      expect(getNewTermField()).toHaveFocus();
      expect(
        screen.getByRole("columnheader", { name: /^term$/i }),
      ).toBeInTheDocument();
      expect(
        screen.queryByTestId("entity-empty-state"),
      ).not.toBeInTheDocument();

      await userEvent.keyboard("{Escape}");

      expect(screen.getByTestId("entity-empty-state")).toBeInTheDocument();
      expect(screen.queryByRole("table")).not.toBeInTheDocument();
    });

    it("does not offer to create a term when read-only", () => {
      setup({ readOnly: true });

      expect(screen.getByText("No terms yet")).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: /new term/i }),
      ).not.toBeInTheDocument();
    });

    it("is not shown while the terms load", () => {
      setup({ isLoading: true });

      expect(
        screen.queryByTestId("entity-empty-state"),
      ).not.toBeInTheDocument();
      expect(screen.queryByText(/No results/)).not.toBeInTheDocument();
      expect(screen.getByRole("table")).toBeInTheDocument();
    });

    it("is not shown when there are terms", () => {
      setup({ glossary: [makeItem()] });

      expect(
        screen.queryByTestId("entity-empty-state"),
      ).not.toBeInTheDocument();
      expect(screen.getByRole("table")).toBeInTheDocument();
    });
  });

  describe("search", () => {
    const glossary = [
      makeItem({ id: 1, term: "ARR", definition: "Annual recurring revenue" }),
      makeItem({ id: 2, term: "Churn", definition: "Customers who cancel" }),
      makeItem({ id: 3, term: "MRR", definition: "Monthly Recurring Revenue" }),
    ];

    it("filters terms by term or definition, case-insensitively", async () => {
      setup({ glossary });

      await userEvent.type(screen.getByPlaceholderText("Search..."), " churn ");
      expect(getTermValues()).toEqual(["Churn"]);

      await userEvent.clear(screen.getByPlaceholderText("Search..."));
      await userEvent.type(
        screen.getByPlaceholderText("Search..."),
        "recurring",
      );
      expect(getTermValues()).toEqual(["ARR", "MRR"]);
    });

    it("shows a no-results message when nothing matches", async () => {
      setup({ glossary, readOnly: true });

      await userEvent.type(screen.getByPlaceholderText("Search..."), "zebra");

      expect(screen.getByText('No results for "zebra"')).toBeInTheDocument();
      expect(screen.queryByText(/No terms yet/i)).not.toBeInTheDocument();
    });

    it("keeps the new term row visible while searching", async () => {
      setup({ glossary });

      await userEvent.type(screen.getByPlaceholderText("Search..."), "zebra");
      await clickNewTerm();

      expect(getNewTermField()).toBeInTheDocument();
    });
  });

  describe("creating", () => {
    it("moves to the definition on Enter and saves trimmed values on the second Enter", async () => {
      const { onCreate } = setup({ glossary: [makeItem()] });

      await clickNewTerm();
      expect(getNewTermField()).toHaveFocus();

      await userEvent.type(getNewTermField(), "  Bird  {Enter}");
      expect(getNewDefinitionField()).toHaveFocus();
      expect(onCreate).not.toHaveBeenCalled();

      await userEvent.type(
        getNewDefinitionField(),
        "  Flies{Shift>}{Enter}{/Shift}sometimes  {Enter}",
      );

      expect(onCreate).toHaveBeenCalledTimes(1);
      expect(onCreate).toHaveBeenCalledWith({
        term: "Bird",
        definition: "Flies\nsometimes",
      });
      expect(screen.queryByPlaceholderText("Boat")).not.toBeInTheDocument();
    });

    it("saves when focus leaves a completed row", async () => {
      const { onCreate } = setup();

      await clickNewTerm();
      await userEvent.type(getNewTermField(), "Bird");
      await userEvent.click(getNewDefinitionField());
      expect(onCreate).not.toHaveBeenCalled();

      await userEvent.type(getNewDefinitionField(), "Flies");
      await userEvent.click(screen.getByRole("button", { name: "Outside" }));

      expect(onCreate).toHaveBeenCalledTimes(1);
      expect(onCreate).toHaveBeenCalledWith({
        term: "Bird",
        definition: "Flies",
      });
    });

    it("keeps an incomplete row open when focus leaves it", async () => {
      const { onCreate } = setup();

      await clickNewTerm();
      await userEvent.type(getNewTermField(), "Bird");
      await userEvent.click(screen.getByRole("button", { name: "Outside" }));

      expect(onCreate).not.toHaveBeenCalled();
      expect(getNewTermField()).toHaveValue("Bird");
    });

    it("discards an empty row when focus leaves it", async () => {
      setup();

      await clickNewTerm();
      await userEvent.click(screen.getByRole("button", { name: "Outside" }));

      expect(screen.queryByPlaceholderText("Boat")).not.toBeInTheDocument();
    });

    it("discards the row on Escape without saving", async () => {
      const { onCreate } = setup();

      await clickNewTerm();
      await userEvent.type(getNewTermField(), "Bird");
      await userEvent.type(getNewDefinitionField(), "Flies{Escape}");

      expect(onCreate).not.toHaveBeenCalled();
      expect(screen.queryByPlaceholderText("Boat")).not.toBeInTheDocument();
    });

    it("reopens the row with the typed values when saving fails", async () => {
      const createResult = defer<boolean>();
      const { onCreate } = setup({ createResult: createResult.promise });

      await clickNewTerm();
      await userEvent.type(getNewTermField(), "Bird");
      await userEvent.type(getNewDefinitionField(), "Flies{Enter}");

      expect(onCreate).toHaveBeenCalledTimes(1);
      expect(screen.queryByPlaceholderText("Boat")).not.toBeInTheDocument();

      createResult.resolve(false);

      expect(await screen.findByPlaceholderText("Boat")).toHaveValue("Bird");
      expect(getNewDefinitionField()).toHaveValue("Flies");
      expect(queryDuplicateWarning()).not.toBeInTheDocument();
    });

    it("keeps a reopened row open when focus leaves it, until Enter retries", async () => {
      const createResult = defer<boolean>();
      const { onCreate } = setup({ createResult: createResult.promise });

      await clickNewTerm();
      await userEvent.type(getNewTermField(), "Bird");
      await userEvent.type(getNewDefinitionField(), "Flies{Enter}");
      createResult.resolve(false);
      expect(await screen.findByPlaceholderText("Boat")).toHaveValue("Bird");

      await userEvent.click(screen.getByRole("button", { name: "Outside" }));

      expect(onCreate).toHaveBeenCalledTimes(1);
      expect(getNewTermField()).toHaveValue("Bird");

      await userEvent.type(getNewDefinitionField(), " ");
      await userEvent.click(screen.getByRole("button", { name: "Outside" }));

      expect(onCreate).toHaveBeenCalledTimes(1);

      await userEvent.type(getNewDefinitionField(), "{Enter}");

      expect(onCreate).toHaveBeenCalledTimes(2);
    });

    it("saves a reopened row when focus leaves it after an edit", async () => {
      const createResult = defer<boolean>();
      const { onCreate } = setup({ createResult: createResult.promise });

      await clickNewTerm();
      await userEvent.type(getNewTermField(), "Bird");
      await userEvent.type(getNewDefinitionField(), "Flies{Enter}");
      createResult.resolve(false);
      expect(await screen.findByPlaceholderText("Boat")).toHaveValue("Bird");

      await userEvent.type(getNewDefinitionField(), " high");
      await userEvent.click(screen.getByRole("button", { name: "Outside" }));

      expect(onCreate).toHaveBeenCalledTimes(2);
      expect(onCreate).toHaveBeenLastCalledWith({
        term: "Bird",
        definition: "Flies high",
      });
    });

    it("blocks saving a term that already exists, case-insensitively", async () => {
      const { onCreate } = setup({ glossary: [makeItem({ term: "Alpha" })] });

      await clickNewTerm();
      await userEvent.type(getNewTermField(), "ALPHA");
      expect(queryDuplicateWarning()).toBeInTheDocument();

      await userEvent.type(getNewDefinitionField(), "Duplicate{Enter}");
      expect(getNewTermField()).toHaveFocus();

      await userEvent.click(screen.getByRole("button", { name: "Outside" }));

      expect(onCreate).not.toHaveBeenCalled();
      expect(getNewTermField()).toHaveValue("ALPHA");
    });
  });

  describe("editing", () => {
    it("saves a trimmed term on Enter", async () => {
      const item = makeItem({ id: 42, term: "Cat", definition: "Meows" });
      const { onEdit } = setup({ glossary: [item] });
      const { term } = getFieldsByTerm("Cat");

      await userEvent.clear(term);
      await userEvent.type(term, "  Kitten  {Enter}");

      expect(onEdit).toHaveBeenCalledTimes(1);
      expect(onEdit).toHaveBeenCalledWith({
        id: 42,
        term: "Kitten",
        definition: "Meows",
      });
      expect(term).not.toHaveFocus();
    });

    it("saves the definition on Enter, keeping Shift+Enter line breaks", async () => {
      const item = makeItem({ id: 42, term: "Cat", definition: "Meows" });
      const { onEdit } = setup({ glossary: [item] });
      const { definition } = getFieldsByTerm("Cat");

      await userEvent.type(definition, "{Shift>}{Enter}{/Shift}Purrs{Enter}");

      expect(onEdit).toHaveBeenCalledTimes(1);
      expect(onEdit).toHaveBeenCalledWith({
        id: 42,
        term: "Cat",
        definition: "Meows\nPurrs",
      });
    });

    it("saves the definition on blur", async () => {
      const item = makeItem({ id: 42, term: "Cat", definition: "Meows" });
      const { onEdit } = setup({ glossary: [item] });
      const { definition } = getFieldsByTerm("Cat");

      await userEvent.type(definition, " loudly");
      await userEvent.click(screen.getByRole("button", { name: "Outside" }));

      expect(onEdit).toHaveBeenCalledWith({
        id: 42,
        term: "Cat",
        definition: "Meows loudly",
      });
    });

    it("reverts on Escape without saving and keeps focus in the field", async () => {
      const item = makeItem({ id: 42, term: "Cat", definition: "Meows" });
      const { onEdit } = setup({ glossary: [item] });
      const { definition } = getFieldsByTerm("Cat");

      await userEvent.type(definition, " loudly{Escape}");

      expect(onEdit).not.toHaveBeenCalled();
      expect(definition).toHaveValue("Meows");
      expect(definition).toHaveFocus();

      await userEvent.click(screen.getByRole("button", { name: "Outside" }));

      expect(onEdit).not.toHaveBeenCalled();
    });

    it("reverts a blank definition without saving", async () => {
      const item = makeItem({ id: 42, term: "Cat", definition: "Meows" });
      const { onEdit } = setup({ glossary: [item] });

      await userEvent.clear(getFieldsByTerm("Cat").definition);
      await userEvent.type(getFieldsByTerm("Cat").definition, "   {Enter}");

      expect(onEdit).not.toHaveBeenCalled();
      expect(getFieldsByTerm("Cat").definition).toHaveValue("Meows");
    });

    it("does not save a field whose value is unchanged", async () => {
      const item = makeItem({ id: 42, term: "Cat", definition: "Meows" });
      const { onEdit } = setup({ glossary: [item] });
      const { term } = getFieldsByTerm("Cat");

      await userEvent.type(term, "{Enter}");
      await userEvent.clear(term);
      await userEvent.type(term, " Cat {Enter}");

      expect(onEdit).not.toHaveBeenCalled();
      expect(term).toHaveValue("Cat");
    });

    it("saves the term on Shift+Enter instead of adding a line break", async () => {
      const item = makeItem({ id: 42, term: "Cat", definition: "Meows" });
      const { onEdit } = setup({ glossary: [item] });
      const { term } = getFieldsByTerm("Cat");

      await userEvent.clear(term);
      await userEvent.type(term, "Kitten{Shift>}{Enter}{/Shift}");

      expect(onEdit).toHaveBeenCalledTimes(1);
      expect(onEdit).toHaveBeenCalledWith({
        id: 42,
        term: "Kitten",
        definition: "Meows",
      });
    });

    it("ignores Enter and Escape while an IME composition is in progress", async () => {
      const item = makeItem({ id: 42, term: "Cat", definition: "Meows" });
      const { onEdit } = setup({ glossary: [item] });
      const { term } = getFieldsByTerm("Cat");

      await userEvent.clear(term);
      await userEvent.type(term, "猫");
      fireEvent.keyDown(term, { key: "Enter", isComposing: true });
      fireEvent.keyDown(term, { key: "Escape", isComposing: true });

      expect(onEdit).not.toHaveBeenCalled();
      expect(term).toHaveValue("猫");
      expect(term).toHaveFocus();
    });

    it("does not warn about the row's own term", async () => {
      setup({ glossary: [makeItem({ term: "Alpha" })] });
      const { term } = getFieldsByTerm("Alpha");

      await userEvent.clear(term);
      await userEvent.type(term, "alpha");

      expect(queryDuplicateWarning()).not.toBeInTheDocument();
    });

    it("warns about and reverts a term that matches another entry", async () => {
      const { onEdit } = setup({
        glossary: [
          makeItem({ id: 1, term: "Alpha", definition: "First" }),
          makeItem({ id: 2, term: "Beta", definition: "Second" }),
        ],
      });
      const { term } = getFieldsByTerm("Alpha");

      await userEvent.clear(term);
      await userEvent.type(term, "beta");
      expect(queryDuplicateWarning()).toBeInTheDocument();

      await userEvent.type(term, "{Enter}");

      expect(onEdit).not.toHaveBeenCalled();
      expect(queryDuplicateWarning()).not.toBeInTheDocument();
      expect(getTermValues()).toEqual(["Alpha", "Beta"]);
    });
  });

  it("sorts by term header", async () => {
    setup({
      glossary: [
        makeItem({ id: 1, term: "Beta", definition: "Second" }),
        makeItem({ id: 2, term: "Alpha", definition: "First" }),
        makeItem({ id: 3, term: "Gamma", definition: "Third" }),
      ],
    });
    const termHeader = screen.getByRole("columnheader", { name: /^term$/i });

    await userEvent.click(termHeader);
    expect(getTermValues()).toEqual(["Alpha", "Beta", "Gamma"]);

    await userEvent.click(termHeader);
    expect(getTermValues()).toEqual(["Gamma", "Beta", "Alpha"]);

    await userEvent.click(termHeader);
    expect(getTermValues()).toEqual(["Beta", "Alpha", "Gamma"]);
    expect(termHeader).not.toHaveAttribute("aria-sort");
  });

  it("sorts from the keyboard and exposes the sort state", async () => {
    setup({
      glossary: [
        makeItem({ id: 1, term: "Beta", definition: "Second" }),
        makeItem({ id: 2, term: "Alpha", definition: "First" }),
        makeItem({ id: 3, term: "Gamma", definition: "Third" }),
      ],
    });
    const termHeader = screen.getByRole("columnheader", { name: /^term$/i });
    const definitionHeader = screen.getByRole("columnheader", {
      name: /^definition$/i,
    });
    expect(termHeader).not.toHaveAttribute("aria-sort");

    termHeader.focus();
    await userEvent.keyboard("{Enter}");
    expect(getTermValues()).toEqual(["Alpha", "Beta", "Gamma"]);
    expect(termHeader).toHaveAttribute("aria-sort", "ascending");

    await userEvent.keyboard(" ");
    expect(getTermValues()).toEqual(["Gamma", "Beta", "Alpha"]);
    expect(termHeader).toHaveAttribute("aria-sort", "descending");

    await userEvent.click(definitionHeader);
    expect(getTermValues()).toEqual(["Alpha", "Beta", "Gamma"]);
    expect(definitionHeader).toHaveAttribute("aria-sort", "ascending");
    expect(termHeader).not.toHaveAttribute("aria-sort");
  });

  it("deletes a record with confirmation", async () => {
    const { onDelete } = setup({
      glossary: [makeItem({ id: 7, term: "DeleteMe" })],
    });

    await userEvent.click(screen.getByRole("button", { name: /delete/i }));
    const modal = await screen.findByRole("dialog");
    await userEvent.click(
      within(modal).getByRole("button", { name: /delete/i }),
    );

    expect(onDelete).toHaveBeenCalledWith(7);
  });

  describe("readOnly", () => {
    it("hides create and delete controls and shows entries as text", () => {
      setup({
        glossary: [makeItem({ term: "Alpha", definition: "First" })],
        readOnly: true,
      });

      expect(
        screen.queryByRole("button", { name: /new term/i }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: /delete/i }),
      ).not.toBeInTheDocument();

      expect(screen.getByText("Alpha")).toBeInTheDocument();
      expect(screen.getByText("First")).toBeInTheDocument();
      expect(
        within(screen.getByRole("table")).queryByRole("textbox"),
      ).not.toBeInTheDocument();
    });
  });

  it("shows an entry the server has not confirmed yet as text, without a delete button", () => {
    setup({
      glossary: [
        makeItem({ id: -1, term: "Boat", definition: "A small vessel" }),
        makeItem({ id: 2, term: "Alpha", definition: "First" }),
      ],
    });

    expect(screen.getByText("Boat")).toBeInTheDocument();
    expect(screen.queryByDisplayValue("Boat")).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Delete Boat" }),
    ).not.toBeInTheDocument();
    expect(screen.getByDisplayValue("Alpha")).toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: "Delete Alpha" }),
    ).toBeInTheDocument();
  });
});
