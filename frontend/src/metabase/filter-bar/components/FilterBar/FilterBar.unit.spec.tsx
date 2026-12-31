import userEvent from "@testing-library/user-event";
import { Selection } from "@tiptap/pm/state";
import {
  type ReactNode,
  createRef,
  useImperativeHandle,
  useState,
} from "react";

import {
  editPill,
  focusBar,
  getEditor,
  getPillTexts,
  getTiptapEditor,
  typeText,
} from "__support__/filter-bar";
import {
  act,
  getConfig,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";

import {
  MOCK_ADAPTER,
  type MockFilter,
  and,
  compose,
  leaf,
  mockExpression,
  mockFilter,
  mockSegment,
  or,
} from "../../test-utils";
import type {
  ExternalEditorProps,
  FilterBarAdapter,
  FilterBarHandle,
  FilterBarTreeAdapter,
  FilterColumn,
  FilterTrees,
  KeyHandler,
  ValuePickerProps,
} from "../../types";

import { FilterBar } from "./FilterBar";

const renderMockExternalEditor = ({
  editor,
  column,
  onChange,
  onClose,
}: ExternalEditorProps<MockFilter>) => (
  <>
    <span>{`Editor for ${editor}`}</span>
    {column && <span>{`New filter on ${column.label}`}</span>}
    <input
      aria-label="Expression"
      onKeyDown={(event) => {
        if (event.key === "Escape") {
          event.preventDefault();
        }
      }}
    />
    <button
      type="button"
      onClick={() => onChange({ type: "segment", name: "Big orders" })}
    >
      Apply
    </button>
    <button type="button" onClick={onClose}>
      Close
    </button>
  </>
);

const PICKER_COLUMN = "status";

type MockValuePickerProps = ValuePickerProps<MockFilter> & {
  onKeyDown: KeyHandler;
};

const MockValuePicker = ({ keys, onKeyDown }: MockValuePickerProps) => {
  useImperativeHandle(keys, () => onKeyDown);
  return <div data-testid="value-picker" />;
};

const FOCUSED_PICKER_COLUMN = "created-at";

const MockFocusedValuePicker = ({
  parts,
  onChange,
  onBack,
}: ValuePickerProps<MockFilter>) => {
  const [text, setText] = useState(parts.values.map(String).join(""));
  return (
    <>
      <input
        aria-label="Range"
        value={text}
        onChange={(event) => setText(event.target.value)}
      />
      <button
        type="button"
        onClick={() => onChange({ values: [text], shouldCommit: true })}
      >
        Pick
      </button>
      <button type="button" onClick={onBack}>
        Back
      </button>
    </>
  );
};

const EDITOR_COLUMN: FilterColumn = {
  key: "time",
  value: "time",
  label: "Time",
  icon: "clock",
  editor: "time-editor",
};

const createAdapter = (
  renderValuePicker: (props: ValuePickerProps<MockFilter>) => ReactNode,
  isLockedFilter?: FilterBarTreeAdapter<MockFilter>["isLockedFilter"],
): FilterBarAdapter<MockFilter> => ({
  tree: (treeIndex) => {
    const mockTreeAdapter = MOCK_ADAPTER.tree(treeIndex);
    return {
      ...mockTreeAdapter,
      isLockedFilter: isLockedFilter ?? mockTreeAdapter.isLockedFilter,
      columnGroups: () => [
        ...mockTreeAdapter.columnGroups(),
        {
          sections: [
            {
              items: [
                { type: "column", column: EDITOR_COLUMN },
                {
                  type: "externalEditor",
                  editor: "custom-expression",
                  label: "Custom expression",
                  icon: "function",
                },
              ],
            },
          ],
        },
      ],
      renderExternalEditor: renderMockExternalEditor,
      renderValuePicker,
    };
  },
});

type Trees = FilterTrees<MockFilter>;

type SetupOpts = {
  value?: Trees;
  autoFocus?: boolean;
  onPickerKeyDown?: KeyHandler;
  isLockedFilter?: FilterBarTreeAdapter<MockFilter>["isLockedFilter"];
};

const setup = async ({
  value = [],
  autoFocus,
  onPickerKeyDown = () => false,
  isLockedFilter,
}: SetupOpts = {}) => {
  const onChange = jest.fn<void, [Trees]>();
  const renderValuePicker = jest.fn<ReactNode, [ValuePickerProps<MockFilter>]>(
    (props) => {
      switch (props.parts.column.value) {
        case PICKER_COLUMN:
          return <MockValuePicker {...props} onKeyDown={onPickerKeyDown} />;
        case FOCUSED_PICKER_COLUMN:
          return <MockFocusedValuePicker {...props} />;
        default:
          return null;
      }
    },
  );
  const ref = createRef<FilterBarHandle<MockFilter>>();
  const adapter = createAdapter(renderValuePicker, isLockedFilter);
  const renderBar = () => (
    <FilterBar
      ref={ref}
      defaultValue={value}
      adapter={adapter}
      autoFocus={autoFocus}
      onChange={onChange}
    />
  );
  const { rerender } = renderWithProviders(renderBar());
  await act(() => Promise.resolve());
  const sendValue = (next: Trees) =>
    act(async () => ref.current?.setValue(next));
  const focus = () =>
    getConfig().asyncWrapper(async () =>
      getConfig().eventWrapper(() => ref.current?.focus()),
    );
  return {
    onChange,
    sendValue,
    focus,
    renderValuePicker,
    rerender: () => rerender(renderBar()),
  };
};

const getErrorElements = () =>
  screen.queryAllByText(
    (_, element) => element?.hasAttribute("data-error") === true,
  );

// Mantine marks the keyboard-selected option only with this attribute, not aria-selected
const getSelectedOption = () =>
  screen
    .queryAllByRole("option")
    .find((option) => option.hasAttribute("data-combobox-selected")) ?? null;

const click = (element: Element) => userEvent.click(element);

const blur = () => click(document.body);

const toggleLastConnector = async () => {
  act(() => {
    const editor = checkNotNull(getTiptapEditor());
    editor.view.focus();
    editor.state.doc.descendants((node, pos) => {
      if (node.type.name === "connector") {
        editor.commands.setNodeSelection(pos);
      }
    });
  });
  await userEvent.keyboard("{Enter}");
};

const setupAndInsideOr = async (last = leaf(mockSegment("C"))) => {
  const result = await setup({
    value: [or(leaf(mockSegment("A")), leaf(mockSegment("B")), last)],
  });
  await toggleLastConnector();
  await result.focus();
  return result;
};

describe("FilterBar", () => {
  describe("pills", () => {
    it("shows a comparison operator by its key", async () => {
      await setup({ value: [leaf(mockFilter("id", ">=", "10"))] });

      expect(getPillTexts()).toEqual(["ID≥10"]);
    });

    it("shows other operators by their label", async () => {
      await setup({ value: [leaf(mockFilter("status", "=", "paid"))] });

      expect(getPillTexts()).toEqual(["Statusispaid"]);
    });

    it("shows the two values of a range apart", async () => {
      await setup({
        value: [leaf(mockFilter("subtotal", "between", "20", "100"))],
      });

      expect(getPillTexts()).toEqual(["Subtotalis between20and100"]);
    });

    it("shows three values and the number of the rest", async () => {
      await setup({
        value: [leaf(mockFilter("state", "=", "CA", "NY", "TX", "WA", "OR"))],
      });

      expect(getPillTexts()).toEqual(["StateisCA, NY, TX, …+2"]);
    });

    it("shows no values for an operator without values", async () => {
      await setup({ value: [leaf(mockFilter("status", "is-empty"))] });

      expect(getPillTexts()).toEqual(["Statusis empty"]);
    });

    it("shows an opaque pill by its name", async () => {
      await setup({ value: [leaf(mockSegment("Active users"))] });

      expect(getPillTexts()).toEqual(["Active users"]);
    });

    it("shows a custom expression as its text", async () => {
      await setup({ value: [leaf(mockExpression("[Subtotal] > 10"))] });

      expect(getPillTexts()).toEqual(["[Subtotal] > 10"]);
    });

    it("hides the and without an or", async () => {
      await setup({
        value: [
          and(
            leaf(mockFilter("count", ">", "5")),
            leaf(mockFilter("count", "<", "10")),
          ),
        ],
      });

      expect(screen.queryByText("and")).not.toBeInTheDocument();
      expect(getPillTexts()).toEqual(["Count>5", "Count<10"]);
    });

    it("shows every bool op and the parentheses once there is an or", async () => {
      await setup({
        value: [
          and(
            leaf(mockFilter("id", "=", "1")),
            or(
              leaf(mockFilter("id", "=", "2")),
              leaf(mockFilter("id", "=", "3")),
              leaf(mockFilter("id", "=", "4")),
            ),
          ),
        ],
      });

      expect(screen.getByText("and")).toBeInTheDocument();
      expect(screen.getAllByText("or")).toHaveLength(2);
      expect(within(getEditor()).getByText("(")).toBeInTheDocument();
      expect(screen.getByText(")")).toBeInTheDocument();
    });
  });

  describe("clear", () => {
    it("clears all filters", async () => {
      const { onChange } = await setup({
        value: [leaf(mockFilter("id", "=", "1"))],
      });

      await userEvent.click(screen.getByLabelText("Clear all filters"));

      expect(onChange).toHaveBeenCalledTimes(1);
      expect(onChange).toHaveBeenCalledWith([]);
      expect(getPillTexts()).toEqual([]);
      expect(
        screen.queryByLabelText("Clear all filters"),
      ).not.toBeInTheDocument();
    });

    it("shows a tooltip on the clear button", async () => {
      await setup({ value: [leaf(mockFilter("id", "=", "1"))] });

      await userEvent.hover(screen.getByLabelText("Clear all filters"));

      expect(screen.getByRole("tooltip")).toHaveTextContent(
        "Clear all filters",
      );
    });

    it("shows the clear button once a pill is added", async () => {
      await setup();
      await focusBar();

      await click(screen.getByText("Active users"));

      expect(screen.getByLabelText("Clear all filters")).toBeInTheDocument();
    });

    it("keeps the clear button while the bar has an error", async () => {
      await setup({ value: [leaf(mockSegment("Active users"))] });
      await focusBar();

      await typeText("(");

      expect(screen.getByLabelText("Clear all filters")).toBeInTheDocument();
    });

    it.each<[string, Trees]>([
      ["no trees", []],
      ["only empty trees", [and(), and()]],
    ])("has no clear button with %s", async (_, value) => {
      await setup({ value });

      expect(
        screen.queryByLabelText("Clear all filters"),
      ).not.toBeInTheDocument();
    });
  });

  describe("locked pills", () => {
    const isIdLocked = (filter: MockFilter) =>
      filter.type === "column" && filter.column === "id";

    it("hides the remove button on a locked pill and resists Backspace and select-all deletion", async () => {
      const locked = mockFilter("id", "=", "1");
      const { onChange } = await setup({
        value: [leaf(locked)],
        isLockedFilter: isIdLocked,
      });

      expect(screen.queryByLabelText("Remove filter")).not.toBeInTheDocument();

      await focusBar();
      await userEvent.keyboard("{Backspace}");
      await userEvent.keyboard("{Control>}a{/Control}{Backspace}");

      expect(getPillTexts()).toEqual(["ID=1"]);
      expect(onChange).not.toHaveBeenCalled();
    });

    it("clears all filters including locked pills when clicking Clear all filters", async () => {
      const locked = mockFilter("id", "=", "1");
      const unlocked = mockSegment("Active users");
      const { onChange } = await setup({
        value: [and(leaf(locked), leaf(unlocked))],
        isLockedFilter: isIdLocked,
      });

      expect(screen.getAllByLabelText("Remove filter")).toHaveLength(1);
      await userEvent.click(screen.getByLabelText("Clear all filters"));

      expect(getPillTexts()).toEqual([]);
      expect(onChange).toHaveBeenCalledWith([]);
      expect(
        screen.queryByLabelText("Clear all filters"),
      ).not.toBeInTheDocument();
    });

    it("allows editing values of a locked pill while blocking column switching", async () => {
      const locked = mockFilter("id", "=", "1");
      const { onChange } = await setup({
        value: [leaf(locked)],
        isLockedFilter: isIdLocked,
      });

      await userEvent.click(screen.getByText("ID"));
      expect(
        screen.queryByRole("option", { name: /Subtotal/ }),
      ).not.toBeInTheDocument();

      await editPill(0);
      expect(screen.queryByLabelText("Remove filter")).not.toBeInTheDocument();
      await userEvent.keyboard("{Backspace}{Backspace}{Backspace}");
      expect(
        screen.queryByRole("option", { name: /Subtotal/ }),
      ).not.toBeInTheDocument();
      await userEvent.keyboard("{Escape}{Escape}");
      expect(getPillTexts()).toEqual(["ID=1"]);

      await editPill(0);
      await userEvent.keyboard("{Backspace}2{Enter}");

      expect(getPillTexts()).toEqual(["ID=2"]);
      expect(onChange).toHaveBeenCalledTimes(1);
    });

    it("rejects external-editor replacements that drop a locked pill's constraint", async () => {
      const lockedExpression = mockExpression("ID > Discount");
      const { onChange } = await setup({
        value: [leaf(lockedExpression)],
        isLockedFilter: (filter) =>
          filter.type === "expression" && filter.expression.includes("ID"),
      });

      await editPill(0);
      await userEvent.click(screen.getByRole("button", { name: "Apply" }));

      expect(getPillTexts()).toEqual(["ID > Discount"]);
      expect(onChange).not.toHaveBeenCalled();
      expect(
        screen.getByText("Editor for custom-expression"),
      ).toBeInTheDocument();
    });
  });

  describe("host value", () => {
    it("shows new trees from the host without calling onChange", async () => {
      const { onChange, sendValue } = await setup({
        value: [leaf(mockFilter("id", "=", "1"))],
      });

      await sendValue([leaf(mockSegment("Active users"))]);

      expect(getPillTexts()).toEqual(["Active users"]);
      expect(onChange).not.toHaveBeenCalled();
    });

    it("replaces the bar when the host sends the same filters", async () => {
      const value = [leaf(mockFilter("id", "=", "1"))];
      const { sendValue } = await setup({ value });
      await focusBar();
      await typeText("sub");

      await sendValue(value);

      expect(getEditor()).not.toHaveTextContent("sub");
    });
  });

  describe("editing", () => {
    it("switches a selected or to and on Enter", async () => {
      const { onChange } = await setup({
        value: [or(leaf(mockSegment("A")), leaf(mockSegment("B")))],
      });
      act(() => {
        const editor = checkNotNull(getTiptapEditor());
        editor.view.focus();
        editor.state.doc.descendants((node, pos) => {
          if (node.type.name === "connector") {
            editor.commands.setNodeSelection(pos);
          }
        });
      });

      await userEvent.keyboard("{Enter}");

      expect(within(getEditor()).getByText("and")).toBeInTheDocument();
      expect(onChange).toHaveBeenLastCalledWith([
        and(leaf(mockSegment("A")), leaf(mockSegment("B"))),
      ]);
    });

    it("puts an and inside an or in parentheses on blur", async () => {
      await setup({
        value: [
          or(
            leaf(mockSegment("A")),
            leaf(mockSegment("B")),
            leaf(mockSegment("C")),
          ),
        ],
      });
      await toggleLastConnector();
      expect(within(getEditor()).queryByText("(")).not.toBeInTheDocument();

      await blur();

      expect(within(getEditor()).getByText("(")).toBeInTheDocument();
      expect(within(getEditor()).getByText(")")).toBeInTheDocument();
    });

    it("calls onChange once with the rest when a pill is removed", async () => {
      const { onChange } = await setup({
        value: [
          and(
            leaf(mockFilter("id", "=", "1")),
            leaf(mockSegment("Active users")),
          ),
        ],
      });

      await userEvent.click(screen.getAllByLabelText("Remove filter")[0]);

      expect(onChange).toHaveBeenCalledTimes(1);
      expect(onChange).toHaveBeenCalledWith([
        leaf(mockSegment("Active users")),
      ]);
      expect(getPillTexts()).toEqual(["Active users"]);
    });

    it("focuses the bar when a pill is removed", async () => {
      await setup({
        value: [
          and(
            leaf(mockFilter("id", "=", "1")),
            leaf(mockSegment("Active users")),
          ),
        ],
      });
      expect(getEditor()).not.toHaveFocus();

      await userEvent.click(screen.getAllByLabelText("Remove filter")[0]);

      expect(getPillTexts()).toEqual(["Active users"]);
      await waitFor(() => expect(getEditor()).toHaveFocus());
    });

    it("focuses the bar when a connector is removed", async () => {
      await setup({
        value: [
          or(leaf(mockSegment("Active users")), leaf(mockSegment("Admins"))),
        ],
      });
      expect(getEditor()).not.toHaveFocus();

      await userEvent.click(within(getEditor()).getByText("or"));

      expect(within(getEditor()).queryByText("or")).not.toBeInTheDocument();
      await waitFor(() => expect(getEditor()).toHaveFocus());
    });

    it("does not focus the bar when a pill is pressed", async () => {
      await setup({ value: [leaf(mockFilter("status", "=", "paid"))] });
      const operator = within(screen.getByTestId("filter-pill")).getByText(
        "is",
      );

      await userEvent.pointer({ keys: "[MouseLeft>]", target: operator });

      expect(getEditor()).not.toHaveFocus();
      expect(screen.queryByText("Orders")).not.toBeInTheDocument();
    });

    it("edits the clicked part of a pill", async () => {
      await setup({ value: [leaf(mockFilter("status", "=", "paid"))] });

      await click(within(screen.getByTestId("filter-pill")).getByText("is"));

      expect(getEditor()).toHaveFocus();
      expect(screen.getByText("is not")).toBeInTheDocument();
      expect(screen.queryByText("Orders")).not.toBeInTheDocument();
    });

    it("edits the clicked part of a draft", async () => {
      await setup({ value: [leaf(mockFilter("status", "=", "paid"))] });
      await click(within(screen.getByTestId("filter-pill")).getByText("is"));

      await click(within(getEditor()).getByText("Status"));

      expect(screen.getByText("Orders")).toBeInTheDocument();
      expect(screen.queryByText("is not")).not.toBeInTheDocument();
    });

    it("opens the editor of a clicked pill with no parts", async () => {
      await setup({ value: [leaf(mockExpression("[Total] > 10"))] });

      await click(screen.getByText("[Total] > 10"));

      expect(
        screen.getByText("Editor for custom-expression"),
      ).toBeInTheDocument();
    });

    it("selects a clicked pill it can't edit", async () => {
      await setup({ value: [leaf(mockSegment("Active users"))] });

      await click(screen.getByText("Active users"));

      expect(getEditor()).toHaveFocus();
      expect(screen.getByTestId("filter-pill")).toHaveAttribute(
        "data-selected",
      );
    });

    it.each([
      { clicked: "20", expected: "Subtotalis between205and100" },
      { clicked: "100", expected: "Subtotalis between20and1005" },
    ])(
      "puts the caret in the clicked value $clicked of a range",
      async ({ clicked, expected }) => {
        await setup({
          value: [leaf(mockFilter("subtotal", "between", "20", "100"))],
        });

        await click(
          within(screen.getByTestId("filter-pill")).getByText(clicked),
        );
        await typeText("5");
        await userEvent.keyboard("{Enter}");

        expect(getPillTexts()).toEqual([expected]);
      },
    );
    it("edits the values when their hidden count is clicked", async () => {
      await setup({
        value: [leaf(mockFilter("state", "=", "CA", "NY", "TX", "WA", "OR"))],
      });

      await click(screen.getByText("+2"));
      await typeText("NV");
      await userEvent.keyboard("{Enter}");

      expect(getPillTexts()).toEqual(["StateisCA, NY, TX, …+3"]);
    });
    it("does not call onChange while a filter is being typed", async () => {
      const { onChange } = await setup();

      await focusBar();
      await typeText("sub");

      expect(onChange).not.toHaveBeenCalled();
    });

    it("commits a changed pill when the bar loses the focus", async () => {
      const { onChange } = await setup({
        value: [leaf(mockFilter("subtotal", ">", "10"))],
      });
      await editPill(0);
      await typeText("0");

      await blur();

      expect(onChange).toHaveBeenCalledTimes(1);
      expect(onChange).toHaveBeenLastCalledWith([
        leaf(mockFilter("subtotal", ">", "100")),
      ]);
    });

    it("commits a new filter when the bar loses the focus", async () => {
      const { onChange } = await setup();
      await focusBar();
      await typeText("subtotal");
      await userEvent.keyboard("{Enter}");
      await typeText("greater than");
      await userEvent.keyboard("{Enter}");
      await typeText("10");

      await blur();

      expect(onChange).toHaveBeenLastCalledWith([
        leaf(mockFilter("subtotal", ">", "10")),
      ]);
    });

    it("does not call onChange for an invalid document", async () => {
      const { onChange } = await setup({
        value: [leaf(mockSegment("Active users"))],
      });

      await focusBar();
      await typeText("(");

      expect(within(getEditor()).getByText("(")).toBeInTheDocument();
      expect(onChange).not.toHaveBeenCalled();
    });
  });

  describe("errors", () => {
    const typeError = async () => {
      await focusBar();
      await typeText(")");
    };

    it("hides an error while typing and shows it on blur", async () => {
      await setup({ value: [leaf(mockSegment("Active users"))] });

      await typeError();

      expect(
        screen.queryByText("Unexpected closing parenthesis"),
      ).not.toBeInTheDocument();
      expect(getErrorElements()).toHaveLength(0);

      await blur();

      expect(
        screen.getByText("Unexpected closing parenthesis"),
      ).toBeInTheDocument();
      expect(getErrorElements()).toHaveLength(1);
      expect(getErrorElements()[0]).toHaveTextContent(")");
    });

    it("hides a shown error when the host sends new trees", async () => {
      const { sendValue } = await setup({
        value: [leaf(mockSegment("Active users"))],
      });
      await typeError();
      await blur();

      await sendValue([leaf(mockFilter("id", "=", "1"))]);

      expect(
        screen.queryByText("Unexpected closing parenthesis"),
      ).not.toBeInTheDocument();
      expect(getPillTexts()).toEqual(["ID=1"]);
    });
  });

  describe("external editor", () => {
    const openExternalEditor = async () => {
      await focusBar();
      await click(screen.getByText("Custom expression"));
    };

    it("opens the editor of its item in place of the column list", async () => {
      await setup();

      await openExternalEditor();

      expect(
        screen.getByText("Editor for custom-expression"),
      ).toBeInTheDocument();
      expect(screen.queryByRole("listbox")).not.toBeInTheDocument();
    });

    it("places the applied filter and calls onChange", async () => {
      const { onChange } = await setup();
      await openExternalEditor();

      await click(screen.getByRole("button", { name: "Apply" }));

      expect(getPillTexts()).toEqual(["Big orders"]);
      expect(onChange).toHaveBeenCalledWith([leaf(mockSegment("Big orders"))]);
      expect(
        screen.queryByRole("button", { name: "Apply" }),
      ).not.toBeInTheDocument();
    });

    it("adds the applied filter before the pill after the caret", async () => {
      const { onChange } = await setup({
        value: [leaf(mockSegment("Active users"))],
      });
      await focusBar();
      await userEvent.keyboard("{Home}");

      await click(screen.getByText("Custom expression"));
      await click(screen.getByRole("button", { name: "Apply" }));

      expect(getPillTexts()).toEqual(["Big orders", "Active users"]);
      expect(onChange).toHaveBeenLastCalledWith([
        and(leaf(mockSegment("Big orders")), leaf(mockSegment("Active users"))),
      ]);
    });

    it.each([
      ["in the bar", () => click(getEditor())],
      ["outside the bar", blur],
    ])("closes on a click %s", async (_where, clickSomewhere) => {
      const { onChange } = await setup();
      await openExternalEditor();

      await clickSomewhere();

      expect(
        screen.queryByText("Editor for custom-expression"),
      ).not.toBeInTheDocument();
      expect(onChange).not.toHaveBeenCalled();
    });

    it("keeps the filters before it when the bar adds parentheses", async () => {
      const { onChange } = await setup({
        value: [
          or(
            leaf(mockSegment("A")),
            leaf(mockSegment("B")),
            leaf(mockSegment("C")),
          ),
        ],
      });
      await toggleLastConnector();
      act(() => {
        checkNotNull(getTiptapEditor()).commands.focus("end");
      });

      await click(screen.getByText("Custom expression"));
      await click(screen.getByRole("button", { name: "Apply" }));

      expect(getPillTexts()).toEqual(["A", "B", "C", "Big orders"]);
      expect(onChange).toHaveBeenLastCalledWith([
        or(
          leaf(mockSegment("A")),
          and(
            leaf(mockSegment("B")),
            leaf(mockSegment("C")),
            leaf(mockSegment("Big orders")),
          ),
        ),
      ]);
    });

    it("replaces the edited filter when the bar adds parentheses", async () => {
      const { onChange } = await setup({
        value: [
          or(
            leaf(mockSegment("A")),
            leaf(mockSegment("B")),
            leaf(mockExpression("[Total] > 10")),
          ),
        ],
      });
      await toggleLastConnector();

      await editPill(2);
      await click(screen.getByRole("button", { name: "Apply" }));

      expect(getPillTexts()).toEqual(["A", "B", "Big orders"]);
      expect(onChange).toHaveBeenLastCalledWith([
        or(
          leaf(mockSegment("A")),
          and(leaf(mockSegment("B")), leaf(mockSegment("Big orders"))),
        ),
      ]);
    });

    it("adds parentheses when it closes on a click outside the bar", async () => {
      await setup({
        value: [
          or(
            leaf(mockSegment("A")),
            leaf(mockSegment("B")),
            leaf(mockSegment("C")),
          ),
        ],
      });
      await toggleLastConnector();
      act(() => {
        checkNotNull(getTiptapEditor()).commands.focus("end");
      });
      await click(screen.getByText("Custom expression"));
      await click(screen.getByRole("textbox", { name: "Expression" }));
      expect(within(getEditor()).queryByText("(")).not.toBeInTheDocument();

      await blur();

      expect(
        screen.queryByText("Editor for custom-expression"),
      ).not.toBeInTheDocument();
      expect(within(getEditor()).getByText("(")).toBeInTheDocument();
    });

    it("opens the column's external editor instead of a draft", async () => {
      const { onChange } = await setup();
      await focusBar();

      await click(screen.getByRole("option", { name: /Time$/ }));

      expect(screen.getByText("Editor for time-editor")).toBeInTheDocument();
      expect(screen.getByText("New filter on Time")).toBeInTheDocument();
      expect(screen.queryByRole("listbox")).not.toBeInTheDocument();

      await click(screen.getByRole("button", { name: "Apply" }));

      expect(getPillTexts()).toEqual(["Big orders"]);
      expect(onChange).toHaveBeenCalledWith([leaf(mockSegment("Big orders"))]);
    });

    it("closes without a change", async () => {
      const { onChange } = await setup();
      await openExternalEditor();

      await click(screen.getByRole("button", { name: "Close" }));

      expect(
        screen.queryByRole("button", { name: "Apply" }),
      ).not.toBeInTheDocument();
      expect(getPillTexts()).toEqual([]);
      expect(onChange).not.toHaveBeenCalled();
    });

    it("closes on Escape", async () => {
      await setup();
      await openExternalEditor();

      act(() => {
        screen.getByRole("button", { name: "Apply" }).focus();
      });
      await userEvent.keyboard("{Escape}");

      expect(
        screen.queryByText("Editor for custom-expression"),
      ).not.toBeInTheDocument();
      await waitFor(() => expect(getEditor()).toHaveFocus());
    });

    it("stays open on Escape that the editor handles itself", async () => {
      await setup();
      await openExternalEditor();

      await click(screen.getByRole("textbox", { name: "Expression" }));
      await userEvent.keyboard("{Escape}");

      expect(
        screen.getByText("Editor for custom-expression"),
      ).toBeInTheDocument();
    });
  });

  describe("caret popup", () => {
    it("shows the column groups when the bar is clicked", async () => {
      await setup();

      await focusBar();

      expect(screen.getByText("Orders")).toBeInTheDocument();
      expect(screen.getByText("Active users")).toBeInTheDocument();
      expect(screen.getByText("Summaries")).toBeInTheDocument();
      expect(screen.getByText("Count")).toBeInTheDocument();
    });

    it("shows the column groups when the host focuses the bar", async () => {
      const { focus } = await setup({
        value: [leaf(mockFilter("status", "=", "paid"))],
      });

      await focus();

      const { state } = checkNotNull(getTiptapEditor());
      expect(getEditor()).toHaveFocus();
      expect(state.selection.from).toBe(Selection.atEnd(state.doc).from);
      expect(screen.getByText("Orders")).toBeInTheDocument();
    });

    it("filters the columns by the typed text", async () => {
      await setup();
      await focusBar();

      await typeText("sub");

      expect(screen.getByText("Subtotal")).toBeInTheDocument();
      expect(screen.queryByText("Status")).not.toBeInTheDocument();
      expect(screen.queryByText("Summaries")).not.toBeInTheDocument();
    });

    it("filters the columns by text composed with an IME", async () => {
      await setup();
      await focusBar();

      await act(() => compose(checkNotNull(getTiptapEditor()), "sub"));

      expect(screen.getByText("Subtotal")).toBeInTheDocument();
      expect(screen.queryByText("Status")).not.toBeInTheDocument();
    });

    it("selects no column until text is typed", async () => {
      await setup();
      await focusBar();
      expect(getSelectedOption()).not.toBeInTheDocument();

      await typeText("sub");
      expect(getSelectedOption()).toHaveTextContent("Subtotal");
    });

    it("keeps the column on Tab after Shift+Tab back to it", async () => {
      await setup();
      await focusBar();
      await typeText("sub");
      await userEvent.keyboard("{Enter}");

      await userEvent.keyboard("{Shift>}{Tab}{/Shift}");
      expect(screen.getByText("Orders")).toBeInTheDocument();

      await userEvent.keyboard("{Tab}");

      expect(within(getEditor()).getByText("Subtotal")).toBeInTheDocument();
      expect(within(getEditor()).queryByText("ID")).not.toBeInTheDocument();
      expect(screen.queryByText("Orders")).not.toBeInTheDocument();
      expect(getSelectedOption()).toHaveTextContent("is between");
    });

    it("keeps the operator on Tab after Shift+Tab back to it", async () => {
      await setup({ value: [leaf(mockFilter("subtotal", ">", "10"))] });
      await editPill(0);
      await userEvent.keyboard("{Shift>}{Tab}{/Shift}");
      expect(screen.getByText("is between")).toBeInTheDocument();

      await userEvent.keyboard("{Tab}5{Enter}");

      expect(getPillTexts()).toEqual(["Subtotal>105"]);
    });

    it("goes from the operator to the start of a range on Tab", async () => {
      await setup({
        value: [leaf(mockFilter("subtotal", "between", "20", "100"))],
      });
      await editPill(0);
      await userEvent.keyboard("{Shift>}{Tab}{Tab}{/Shift}");

      await userEvent.keyboard("{Tab}5{Enter}");

      expect(getPillTexts()).toEqual(["Subtotalis between205and100"]);
    });

    it("selects the first operator", async () => {
      await setup();
      await focusBar();
      await typeText("sub");

      await userEvent.keyboard("{Enter}");

      expect(getSelectedOption()).toHaveTextContent("is between");
    });

    it("shows typed text as text until a column is picked", async () => {
      await setup();
      await focusBar();
      await typeText("sub");
      expect(within(getEditor()).getByText("sub")).toBeInTheDocument();
      expect(screen.queryByLabelText("Remove filter")).not.toBeInTheDocument();

      await userEvent.keyboard("{Enter}");

      expect(screen.getByLabelText("Remove filter")).toBeInTheDocument();
    });

    it("shows a pill being edited as a pill", async () => {
      await setup({ value: [leaf(mockFilter("id", "=", "1"))] });
      await editPill(0);
      expect(screen.getByLabelText("Remove filter")).toBeInTheDocument();
    });

    it("keeps the selected operator when the bar re-renders", async () => {
      const { rerender } = await setup();
      await focusBar();
      await typeText("sub");
      await userEvent.keyboard("{Enter}{ArrowDown}{ArrowDown}");
      expect(getSelectedOption()).toHaveTextContent("is not");

      rerender();

      expect(getSelectedOption()).toHaveTextContent("is not");
    });

    it.each(["{Enter}", "{Tab}"])(
      "goes to the operators when %s picks a column",
      async (key) => {
        await setup();
        await focusBar();
        await typeText("sub");

        await userEvent.keyboard(key);

        expect(screen.getByText("is between")).toBeInTheDocument();
        expect(screen.queryByText("Orders")).not.toBeInTheDocument();
      },
    );

    it("collapses a group when its header is clicked", async () => {
      await setup();
      await focusBar();

      await click(screen.getByText("Orders"));

      expect(screen.queryByText("ID")).not.toBeInTheDocument();
      expect(screen.getByText("Orders")).toBeInTheDocument();
      expect(screen.getByText("Count")).toBeInTheDocument();
    });

    it("offers OR for a typed or and inserts it", async () => {
      await setup({ value: [leaf(mockSegment("Active users"))] });
      await focusBar();
      await typeText("or");
      expect(screen.getByRole("option", { name: "OR" })).toBeInTheDocument();

      await userEvent.keyboard("{Enter}");

      expect(within(getEditor()).getByText("or")).toBeInTheDocument();
    });

    it("commits a segment as a pill", async () => {
      const { onChange } = await setup();
      await focusBar();

      await click(screen.getByText("Active users"));

      expect(getPillTexts()).toEqual(["Active users"]);
      expect(onChange).toHaveBeenLastCalledWith([
        leaf(mockSegment("Active users")),
      ]);
    });

    it("opens the column list again after a pick", async () => {
      await setup();
      await focusBar();

      await click(screen.getByText("Active users"));

      expect(screen.getByRole("listbox")).toBeInTheDocument();
      expect(screen.getByText("Subtotal")).toBeInTheDocument();
    });

    it("places a picked filter after the bar added parentheses", async () => {
      const { onChange, focus } = await setupAndInsideOr();
      await blur();
      expect(within(getEditor()).getByText("(")).toBeInTheDocument();
      await focus();

      await click(screen.getByText("Active users"));

      expect(getPillTexts()).toEqual(["A", "B", "C", "Active users"]);
      expect(onChange).toHaveBeenLastCalledWith([
        or(
          leaf(mockSegment("A")),
          and(
            leaf(mockSegment("B")),
            leaf(mockSegment("C")),
            leaf(mockSegment("Active users")),
          ),
        ),
      ]);
    });

    it("drops typed text and adds parentheses when the bar loses the focus", async () => {
      const { onChange } = await setupAndInsideOr();
      await typeText("act");
      expect(screen.getByRole("listbox")).toBeInTheDocument();

      await blur();

      expect(screen.queryByRole("listbox")).not.toBeInTheDocument();
      expect(getEditor()).not.toHaveTextContent("act");
      expect(within(getEditor()).getByText("(")).toBeInTheDocument();
      expect(getPillTexts()).toEqual(["A", "B", "C"]);
      expect(onChange).toHaveBeenCalledTimes(1);
    });

    it("commits an operator without values right away", async () => {
      await setup();
      await focusBar();
      await typeText("status");
      await userEvent.keyboard("{Enter}");

      await typeText("is empty");
      await userEvent.keyboard("{Enter}");

      expect(getPillTexts()).toEqual(["Statusis empty"]);
    });

    it("puts a Summaries column into the next tree", async () => {
      const { onChange } = await setup();
      await focusBar();
      await typeText("count");
      await userEvent.keyboard("{Enter}");

      await typeText("is empty");
      await userEvent.keyboard("{Enter}");

      expect(onChange).toHaveBeenLastCalledWith([
        and(),
        leaf(mockFilter("count", "is-empty")),
      ]);
    });

    it("offers the first tree columns again after a Summaries filter is added", async () => {
      const { onChange } = await setup({
        value: [leaf(mockSegment("Active users"))],
      });
      act(() => {
        const editor = checkNotNull(getTiptapEditor());
        editor.view.focus();
        editor.commands.setTextSelection(editor.state.doc.content.size);
      });
      await typeText("count");
      await userEvent.keyboard("{Enter}");

      await typeText("is empty");
      await userEvent.keyboard("{Enter}");

      expect(onChange).toHaveBeenLastCalledWith([
        leaf(mockSegment("Active users")),
        leaf(mockFilter("count", "is-empty")),
      ]);
      expect(screen.getByText("Subtotal")).toBeInTheDocument();
    });

    it.each(["{ArrowUp}", "{ArrowUp}{ArrowDown}{ArrowUp}"])(
      "wraps around the operators with %s",
      async (keys) => {
        await setup();
        await focusBar();
        await typeText("status");
        await userEvent.keyboard("{Enter}");

        await userEvent.keyboard(`${keys}{Enter}`);

        expect(getPillTexts()).toEqual(["Statusis empty"]);
      },
    );
  });

  describe("value picker", () => {
    const goToValues = async (column: string, operator: string) => {
      await focusBar();
      await typeText(column);
      await userEvent.keyboard("{Enter}");
      await click(screen.getByText(operator));
    };

    it("renders the picker only at the value step", async () => {
      await setup();

      await focusBar();
      expect(screen.queryByTestId("value-picker")).not.toBeInTheDocument();

      await goToValues(PICKER_COLUMN, "is");
      expect(screen.getByTestId("value-picker")).toBeInTheDocument();
    });

    it("passes the draft parts and the typed text", async () => {
      const { renderValuePicker } = await setup();
      await goToValues(PICKER_COLUMN, "is");

      expect(renderValuePicker.mock.lastCall?.[0]).toMatchObject({
        parts: {
          column: { value: PICKER_COLUMN },
          operator: { operator: "=" },
          values: [],
        },
        inputIndex: 0,
        query: "",
      });

      await typeText("pe");

      expect(renderValuePicker.mock.lastCall?.[0]).toMatchObject({
        query: "pe",
      });
    });

    it("passes the other filters of an edited pill", async () => {
      const filter = mockFilter(PICKER_COLUMN, "=", "paid");
      const otherFilter = mockFilter("id", ">=", "10");
      const { renderValuePicker } = await setup({
        value: [and(leaf(filter), leaf(otherFilter))],
      });

      await editPill(0);

      expect(screen.getByTestId("value-picker")).toBeInTheDocument();
      expect(renderValuePicker.mock.lastCall?.[0].otherFilters).toEqual(
        and(leaf(otherFilter)),
      );
    });

    it("leaves out the whole OR of an edited pill", async () => {
      const otherFilter = mockFilter("id", ">=", "10");
      const { renderValuePicker } = await setup({
        value: [
          and(
            leaf(otherFilter),
            or(
              leaf(mockFilter(PICKER_COLUMN, "=", "paid")),
              leaf(mockFilter(PICKER_COLUMN, "=", "refunded")),
            ),
          ),
        ],
      });

      await editPill(1);

      expect(renderValuePicker.mock.lastCall?.[0].otherFilters).toEqual(
        and(leaf(otherFilter)),
      );
    });

    it("passes the other filters of the tree of an edited pill", async () => {
      const { renderValuePicker } = await setup({
        value: [
          leaf(mockFilter("id", ">=", "10")),
          leaf(mockFilter(PICKER_COLUMN, "=", "paid")),
        ],
      });

      await editPill(1);

      expect(renderValuePicker.mock.lastCall?.[0].otherFilters).toEqual(and());
    });

    it("passes no other filters when the bar has an error", async () => {
      const { renderValuePicker } = await setup({
        value: [leaf(mockFilter(PICKER_COLUMN, "=", "paid"))],
      });
      await focusBar();
      await typeText(")");

      await editPill(0);

      expect(screen.getByTestId("value-picker")).toBeInTheDocument();
      expect(renderValuePicker.mock.lastCall?.[0].otherFilters).toBeUndefined();
    });

    it("passes no other filters for a new draft", async () => {
      const { renderValuePicker } = await setup();

      await goToValues(PICKER_COLUMN, "is");

      expect(screen.getByTestId("value-picker")).toBeInTheDocument();
      expect(renderValuePicker.mock.lastCall?.[0].otherFilters).toBeUndefined();
    });

    it("sets the draft values without committing", async () => {
      const { onChange, renderValuePicker } = await setup();
      await goToValues(PICKER_COLUMN, "is");

      await act(async () =>
        renderValuePicker.mock.lastCall?.[0].onChange({
          values: ["paid", "refunded"],
          shouldCommit: false,
        }),
      );

      expect(renderValuePicker.mock.lastCall?.[0]).toMatchObject({
        parts: { values: ["paid", "refunded"] },
      });
      expect(screen.getByTestId("value-picker")).toBeInTheDocument();
      expect(getPillTexts()).toEqual([]);
      expect(onChange).not.toHaveBeenCalled();
    });

    it("applies the draft values and keeps the picker open", async () => {
      const { onChange, renderValuePicker } = await setup();
      await goToValues(PICKER_COLUMN, "is");
      const getPickerProps = () =>
        checkNotNull(renderValuePicker.mock.lastCall)[0];
      const pickValues = async (values: string[]) => {
        await act(async () =>
          getPickerProps().onChange({ values, shouldCommit: false }),
        );
        await act(async () => getPickerProps().onApply());
      };

      await pickValues(["paid"]);

      expect(onChange).toHaveBeenCalledTimes(1);
      expect(onChange).toHaveBeenLastCalledWith([
        leaf(mockFilter(PICKER_COLUMN, "=", "paid")),
      ]);
      expect(screen.getByTestId("value-picker")).toBeInTheDocument();
      expect(getPickerProps()).toMatchObject({ parts: { values: ["paid"] } });

      await pickValues(["refunded"]);

      expect(onChange).toHaveBeenCalledTimes(2);
      expect(onChange).toHaveBeenLastCalledWith([
        leaf(mockFilter(PICKER_COLUMN, "=", "refunded")),
      ]);
      expect(screen.getByTestId("value-picker")).toBeInTheDocument();

      await blur();

      expect(onChange).toHaveBeenCalledTimes(2);
      expect(getPillTexts()).toEqual(["Statusisrefunded"]);
    });

    it("does not apply a draft without values", async () => {
      const { onChange, renderValuePicker } = await setup();
      await goToValues(PICKER_COLUMN, "is");

      await act(async () => renderValuePicker.mock.lastCall?.[0].onApply());

      expect(onChange).not.toHaveBeenCalled();
      expect(screen.getByTestId("value-picker")).toBeInTheDocument();
    });

    it("commits the draft with the picked values", async () => {
      const { onChange, renderValuePicker } = await setup();
      await goToValues(PICKER_COLUMN, "is");

      await act(async () =>
        renderValuePicker.mock.lastCall?.[0].onChange({
          values: ["paid"],
          shouldCommit: true,
        }),
      );

      expect(onChange).toHaveBeenCalledTimes(1);
      expect(onChange).toHaveBeenLastCalledWith([
        leaf(mockFilter(PICKER_COLUMN, "=", "paid")),
      ]);
      expect(screen.queryByTestId("value-picker")).not.toBeInTheDocument();
    });

    it("lets the picker handle keys before the bar", async () => {
      const onPickerKeyDown = jest
        .fn<boolean, [KeyboardEvent]>()
        .mockReturnValue(true);
      const { onChange } = await setup({ onPickerKeyDown });
      await goToValues(PICKER_COLUMN, "is");
      await typeText("re");

      await userEvent.keyboard("{Enter}");

      expect(onPickerKeyDown).toHaveBeenLastCalledWith(
        expect.objectContaining({ key: "Enter" }),
      );
      expect(onChange).not.toHaveBeenCalled();
      expect(screen.getByTestId("value-picker")).toBeInTheDocument();
    });

    it("handles keys the picker does not", async () => {
      const onPickerKeyDown = jest
        .fn<boolean, [KeyboardEvent]>()
        .mockReturnValue(false);
      const { onChange } = await setup({ onPickerKeyDown });
      await goToValues(PICKER_COLUMN, "is");
      await typeText("re");

      await userEvent.keyboard("{Enter}");

      expect(onPickerKeyDown).toHaveBeenLastCalledWith(
        expect.objectContaining({ key: "Enter" }),
      );
      expect(onChange).toHaveBeenLastCalledWith([
        leaf(mockFilter(PICKER_COLUMN, "=", "re")),
      ]);
    });

    it("shows no popover when the adapter has no picker for the column", async () => {
      const { onChange } = await setup();

      await goToValues("subtotal", "greater than");

      expect(screen.queryByTestId("value-picker")).not.toBeInTheDocument();
      await typeText("10");
      await userEvent.keyboard("{Enter}");
      expect(onChange).toHaveBeenLastCalledWith([
        leaf(mockFilter("subtotal", ">", "10")),
      ]);
    });

    it("commits a new filter when the bar adds parentheses on blur", async () => {
      const { onChange, renderValuePicker } = await setupAndInsideOr();
      await typeText(PICKER_COLUMN);
      await userEvent.keyboard("{Enter}");
      await click(screen.getByText("is"));
      await act(async () =>
        renderValuePicker.mock.lastCall?.[0].onChange({
          values: ["paid"],
          shouldCommit: false,
        }),
      );

      await blur();

      expect(screen.queryByTestId("value-picker")).not.toBeInTheDocument();
      expect(within(getEditor()).getByText("(")).toBeInTheDocument();
      expect(getPillTexts()).toHaveLength(4);
      expect(onChange).toHaveBeenLastCalledWith([
        or(
          leaf(mockSegment("A")),
          and(
            leaf(mockSegment("B")),
            leaf(mockSegment("C")),
            leaf(mockFilter(PICKER_COLUMN, "=", "paid")),
          ),
        ),
      ]);
    });

    it("commits an edited pill when the bar adds parentheses on blur", async () => {
      const { onChange } = await setupAndInsideOr(
        leaf(mockFilter("subtotal", ">", "10")),
      );
      await editPill(2);
      await typeText("0");

      await blur();

      expect(within(getEditor()).getByText("(")).toBeInTheDocument();
      expect(getPillTexts()).toHaveLength(3);
      expect(onChange).toHaveBeenLastCalledWith([
        or(
          leaf(mockSegment("A")),
          and(leaf(mockSegment("B")), leaf(mockFilter("subtotal", ">", "100"))),
        ),
      ]);
    });

    it("hides the picker when the bar loses focus", async () => {
      await setup();
      await goToValues(PICKER_COLUMN, "is");

      await blur();

      expect(screen.queryByTestId("value-picker")).not.toBeInTheDocument();
    });
  });

  describe("value picker with the focus", () => {
    const openPicker = async () => {
      await focusBar();
      await typeText("created");
      await userEvent.keyboard("{Enter}");
      await click(screen.getByText("Relative date range…"));
      await waitFor(() => expect(getRangeInput()).toHaveFocus());
    };

    const PICKED_VALUE = [
      leaf(mockFilter(FOCUSED_PICKER_COLUMN, "relative", "previous 3 days")),
    ];

    const openEditedPicker = async () => {
      await editPill(0);
      await waitFor(() => expect(getRangeInput()).toHaveFocus());
    };

    const getRangeInput = () => screen.getByRole("textbox", { name: "Range" });

    const queryRangeInput = () =>
      screen.queryByRole("textbox", { name: "Range" });

    const isBarFocused = () => getTiptapEditor()?.isFocused;

    it("takes the focus and keeps the draft while its input is used", async () => {
      const { onChange } = await setup();
      await openPicker();

      await userEvent.type(getRangeInput(), "previous 3 days");

      expect(getRangeInput()).toHaveFocus();
      expect(getRangeInput()).toHaveValue("previous 3 days");
      expect(getEditor()).toHaveTextContent("Created At");
      expect(isBarFocused()).toBe(false);
      expect(onChange).not.toHaveBeenCalled();
    });

    it("ignores text typed into the draft, as its value is edited in the picker", async () => {
      await setup();
      await openPicker();
      const editor = checkNotNull(getTiptapEditor());
      const docBefore = editor.getJSON();

      await typeText("abc");

      expect(editor.getJSON()).toEqual(docBefore);
    });

    it("shows … for the value in the draft", async () => {
      await setup();
      await openPicker();

      expect(
        within(getEditor()).getByText(
          (_, element) => element?.getAttribute("data-placeholder") === "…",
        ),
      ).toBeInTheDocument();
    });

    it("commits the picked value and gives the focus back to the bar", async () => {
      const { onChange } = await setup();
      await openPicker();

      await userEvent.type(getRangeInput(), "previous 3 days");
      await click(screen.getByRole("button", { name: "Pick" }));

      expect(onChange).toHaveBeenLastCalledWith([
        leaf(mockFilter(FOCUSED_PICKER_COLUMN, "relative", "previous 3 days")),
      ]);
      expect(getPillTexts()).toEqual(["Created Atinprevious 3 days"]);
      expect(queryRangeInput()).not.toBeInTheDocument();
      await waitFor(() => expect(isBarFocused()).toBe(true));
    });

    it("goes back to the operator list and gives the focus back to the bar on Back", async () => {
      const { onChange } = await setup();
      await openPicker();

      await click(screen.getByRole("button", { name: "Back" }));

      expect(queryRangeInput()).not.toBeInTheDocument();
      expect(
        await screen.findByRole("option", { name: "Relative date range…" }),
      ).toBeInTheDocument();
      expect(getEditor()).toHaveTextContent("Created At");
      expect(onChange).not.toHaveBeenCalled();
      await waitFor(() => expect(isBarFocused()).toBe(true));
    });

    it("removes a new draft and gives the focus back to the bar on Escape", async () => {
      const { onChange } = await setup();
      await openPicker();

      await userEvent.keyboard("{Escape}");

      expect(queryRangeInput()).not.toBeInTheDocument();
      expect(getEditor()).not.toHaveTextContent("Created At");
      expect(onChange).not.toHaveBeenCalled();
      await waitFor(() => expect(isBarFocused()).toBe(true));
    });

    it("shows the picked value in the draft's input instead of as a separate part", async () => {
      await setup({ value: PICKED_VALUE });
      await openEditedPicker();

      const valuePart = within(getEditor()).getByText(
        (_, element) => element?.classList.contains("node-value") ?? false,
      );
      expect(valuePart).toHaveAttribute("data-hidden");
      expect(
        within(valuePart).getByText("previous 3 days"),
      ).toBeInTheDocument();
      expect(within(getEditor()).getAllByText("previous 3 days")).toHaveLength(
        2,
      );
    });

    it("restores an edited pill on Escape", async () => {
      const { onChange } = await setup({ value: PICKED_VALUE });
      await openEditedPicker();
      expect(getRangeInput()).toHaveValue("previous 3 days");

      await userEvent.keyboard("{Escape}");

      expect(queryRangeInput()).not.toBeInTheDocument();
      expect(getPillTexts()).toEqual(["Created Atinprevious 3 days"]);
      expect(onChange).not.toHaveBeenCalled();
    });

    it("removes the draft on a click outside the bar", async () => {
      const { onChange } = await setup();
      await openPicker();

      await blur();

      expect(queryRangeInput()).not.toBeInTheDocument();
      expect(getEditor()).not.toHaveTextContent("Created At");
      expect(isBarFocused()).toBe(false);
      expect(onChange).not.toHaveBeenCalled();
    });

    it("places the picked value before the bar adds parentheses", async () => {
      const { onChange } = await setupAndInsideOr();
      await typeText("created");
      await userEvent.keyboard("{Enter}");
      await click(screen.getByText("Relative date range…"));
      await waitFor(() => expect(getRangeInput()).toHaveFocus());
      expect(within(getEditor()).queryByText("(")).not.toBeInTheDocument();

      await userEvent.type(getRangeInput(), "previous 3 days");
      await click(screen.getByRole("button", { name: "Pick" }));

      expect(getPillTexts()).toEqual([
        "A",
        "B",
        "C",
        "Created Atinprevious 3 days",
      ]);
      expect(onChange).toHaveBeenLastCalledWith([
        or(
          leaf(mockSegment("A")),
          and(leaf(mockSegment("B")), leaf(mockSegment("C")), ...PICKED_VALUE),
        ),
      ]);
      await waitFor(() => expect(isBarFocused()).toBe(true));

      await blur();

      expect(within(getEditor()).getByText("(")).toBeInTheDocument();
      expect(getPillTexts()).toHaveLength(4);
    });

    it("adds parentheses when it closes on a click outside the bar", async () => {
      const { onChange } = await setupAndInsideOr();
      await typeText("created");
      await userEvent.keyboard("{Enter}");
      await click(screen.getByText("Relative date range…"));
      await waitFor(() => expect(getRangeInput()).toHaveFocus());

      await blur();

      expect(queryRangeInput()).not.toBeInTheDocument();
      expect(within(getEditor()).getByText("(")).toBeInTheDocument();
      expect(getPillTexts()).toEqual(["A", "B", "C"]);
      expect(onChange).toHaveBeenCalledTimes(1);
    });

    it("leaves a click in the draft to the bar", async () => {
      await setup();
      await openPicker();

      await click(within(getEditor()).getByText("in"));

      expect(queryRangeInput()).not.toBeInTheDocument();
      expect(getEditor()).toHaveTextContent("Created At");
      expect(
        screen.getByRole("option", { name: "Relative date range…" }),
      ).toBeInTheDocument();
    });
  });

  describe("focus", () => {
    it("focuses the bar with autoFocus", async () => {
      await setup({ autoFocus: true });

      await waitFor(() => expect(getEditor()).toHaveFocus());
    });

    it("loses the focus on Escape outside a pill and shows the columns when focused again", async () => {
      const { focus } = await setup();
      await focus();
      expect(screen.getByText("Orders")).toBeInTheDocument();

      await userEvent.keyboard("{Escape}");

      await waitFor(() => expect(getEditor()).not.toHaveFocus());
      expect(screen.queryByText("Orders")).not.toBeInTheDocument();

      await focus();

      expect(screen.getByText("Orders")).toBeInTheDocument();
    });

    it("keeps the focus on Escape in a pill being edited", async () => {
      await setup({ value: [leaf(mockFilter("id", "=", "1"))] });
      await editPill(0);

      await userEvent.keyboard("{Escape}");

      expect(getEditor()).toHaveFocus();
      expect(getPillTexts()).toHaveLength(1);
    });

    it("puts the caret in the first tree when the last trees are empty", async () => {
      await setup({ value: [leaf(mockSegment("A")), and()], autoFocus: true });

      expect(await screen.findByText("Active users")).toBeInTheDocument();
    });
  });
});
