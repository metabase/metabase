import userEvent from "@testing-library/user-event";
import { type ReactNode, createRef } from "react";

import { act, renderWithProviders, screen, within } from "__support__/ui";

import { CheckboxValueList } from "./CheckboxValueList";
import type { CheckboxValueOption } from "./types";
import { VALUES_LIMIT } from "./utils";

const OPTIONS: CheckboxValueOption[] = [
  { value: "1", label: "Amazon" },
  { value: "2", label: "Apple" },
  { value: "3", label: "Facebook" },
];

const LONG_LIST_OPTIONS: CheckboxValueOption[] = [
  ...OPTIONS,
  { value: "4", label: "Google" },
  { value: "5", label: "Microsoft" },
  { value: "6", label: "Netflix" },
  { value: "7", label: "Nvidia" },
  { value: "8", label: "Oracle" },
  { value: "9", label: "Tesla" },
];

type SetupOpts = {
  options?: CheckboxValueOption[];
  selectedValues?: string[];
  query?: string;
  counts?: ReadonlyMap<string, number> | null;
  renderLabel?: (option: CheckboxValueOption) => ReactNode;
};

const setup = ({
  options = OPTIONS,
  selectedValues = [],
  query = "",
  counts = null,
  renderLabel,
}: SetupOpts = {}) => {
  const onChange = jest.fn<void, [string[]]>();
  const keys = createRef<(event: KeyboardEvent) => boolean>();
  type ListProps = {
    options: CheckboxValueOption[];
    selectedValues: string[];
    query: string;
  };
  const initialProps: ListProps = { options, selectedValues, query };
  const renderList = (props: ListProps) => (
    <CheckboxValueList
      options={props.options}
      selectedValues={props.selectedValues}
      query={props.query}
      keys={keys}
      onChange={onChange}
      counts={counts}
      allowSelectAll
      emptyMessage={`No match for ${props.query.trim()}`}
      renderLabel={renderLabel}
    />
  );
  const { rerender } = renderWithProviders(renderList(initialProps));
  const update = (changes: Partial<ListProps>) =>
    rerender(renderList({ ...initialProps, ...changes }));
  const pressKey = (key: string) => {
    let isHandled = false;
    act(() => {
      isHandled =
        keys.current?.(new KeyboardEvent("keydown", { key })) ?? false;
    });
    return isHandled;
  };
  return { onChange, pressKey, update };
};

const getOptionLabels = () =>
  screen.getAllByRole("option").map((option) => option.textContent);

const getSelectAllCheckbox = () =>
  within(screen.getByRole("option", { name: "Select all" })).getByRole(
    "checkbox",
    { hidden: true },
  );

describe("CheckboxValueList", () => {
  describe("counts", () => {
    const COUNTS = new Map([
      ["1", 1500],
      ["2", 42],
    ]);

    const WIDE_WINDOW_WIDTH = 2000;

    const setupWideWindow = () => {
      document.documentElement.style.fontSize = "16px";
      jest
        .spyOn(HTMLElement.prototype, "clientWidth", "get")
        .mockReturnValue(WIDE_WINDOW_WIDTH);
    };

    const queryCountInRow = (label: string | RegExp, count: string) =>
      within(screen.getByRole("option", { name: label })).queryByText(count);

    afterEach(() => {
      document.documentElement.style.fontSize = "";
      jest.restoreAllMocks();
    });

    it("shows the row count of each value and 0 for a value without rows", () => {
      setup({ counts: COUNTS });

      expect(screen.getByText("1.5k")).toBeInTheDocument();
      expect(screen.getByText("42")).toBeInTheDocument();
      expect(screen.getAllByText("0")).toHaveLength(1);
      expect(getOptionLabels()).toHaveLength(OPTIONS.length + 1);
    });

    it("shows the counts as bars beside the rows of a short list", () => {
      setupWideWindow();
      setup({ counts: COUNTS });

      expect(screen.getByText("42")).toBeInTheDocument();
      expect(queryCountInRow("Apple", "42")).not.toBeInTheDocument();
    });

    it("shows the counts in the rows of a long list", () => {
      setupWideWindow();
      setup({ options: LONG_LIST_OPTIONS, counts: COUNTS });

      expect(queryCountInRow(/Apple/, "42")).toBeInTheDocument();
    });

    it("shows the counts in the rows when the bars do not fit", () => {
      setup({ counts: COUNTS });

      expect(queryCountInRow(/Apple/, "42")).toBeInTheDocument();
    });

    it("toggles a value by a click on its bar", async () => {
      setupWideWindow();
      const { onChange } = setup({ counts: COUNTS });

      await userEvent.click(screen.getByText("42"));

      expect(onChange).toHaveBeenCalledTimes(1);
      expect(onChange).toHaveBeenCalledWith(["2"]);
    });
  });

  it("shows every option under a Select all row", () => {
    setup();

    expect(getOptionLabels()).toEqual([
      "Select all",
      "Amazon",
      "Apple",
      "Facebook",
    ]);
  });

  it("checks the selected values", () => {
    setup({ selectedValues: ["2"] });

    expect(screen.getByRole("option", { name: "Apple" })).toBeChecked();
    expect(screen.getByRole("option", { name: "Amazon" })).not.toBeChecked();
    expect(getSelectAllCheckbox()).toBePartiallyChecked();
  });

  it("leaves Select all unchecked when no value is checked", () => {
    setup();

    expect(getSelectAllCheckbox()).not.toBeChecked();
    expect(getSelectAllCheckbox()).not.toBePartiallyChecked();
  });

  it("checks Select all when every value is checked", () => {
    setup({ selectedValues: ["1", "2", "3"] });

    expect(getSelectAllCheckbox()).toBeChecked();
  });

  it("shows only the options containing the query, without Select all", () => {
    setup({ query: " AP " });

    expect(getOptionLabels()).toEqual(["Apple"]);
  });

  it("shows the empty message when no option matches", () => {
    setup({ query: " xyz " });

    expect(screen.queryByRole("option")).not.toBeInTheDocument();
    expect(screen.getByText("No match for xyz")).toBeInTheDocument();
  });

  it("renders the label of each option, but not of Select all", () => {
    setup({ renderLabel: ({ value, label }) => `${label} (${value})` });

    expect(getOptionLabels()).toEqual([
      "Select all",
      "Amazon (1)",
      "Apple (2)",
      "Facebook (3)",
    ]);
  });

  it("searches the options by their label, not by the rendered label", () => {
    setup({
      query: "apple",
      renderLabel: ({ value }) => `Company ${value}`,
    });

    expect(getOptionLabels()).toEqual(["Company 2"]);
  });

  it("puts the initially selected values first", () => {
    setup({ selectedValues: ["3"] });

    expect(getOptionLabels()).toEqual([
      "Select all",
      "Facebook",
      "Amazon",
      "Apple",
    ]);
  });

  it("puts custom values last", () => {
    const { update } = setup({ selectedValues: ["2"] });

    update({ selectedValues: ["3", "custom"] });

    expect(getOptionLabels()).toEqual([
      "Select all",
      "Apple",
      "Amazon",
      "Facebook",
      "custom",
    ]);
  });

  it("does not move values checked after the list opened", () => {
    const { update } = setup();

    update({ selectedValues: ["3"] });

    expect(getOptionLabels()).toEqual([
      "Select all",
      "Amazon",
      "Apple",
      "Facebook",
    ]);
    expect(screen.getByRole("option", { name: "Facebook" })).toBeChecked();
  });

  it("checks a value on click", async () => {
    const { onChange } = setup({ selectedValues: ["1"] });

    await userEvent.click(screen.getByRole("option", { name: "Apple" }));

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(onChange).toHaveBeenLastCalledWith(["1", "2"]);
  });

  it("checks a value on a click on its checkbox", async () => {
    const { onChange } = setup();

    const option = screen.getByRole("option", { name: "Apple" });
    await userEvent.click(
      within(option).getByRole("checkbox", { hidden: true }),
    );

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(onChange).toHaveBeenLastCalledWith(["2"]);
  });

  it("unchecks a value on click", async () => {
    const { onChange } = setup({ selectedValues: ["1", "2"] });

    await userEvent.click(screen.getByRole("option", { name: "Amazon" }));

    expect(onChange).toHaveBeenLastCalledWith(["2"]);
  });

  it("selects all values", async () => {
    const { onChange } = setup({ selectedValues: ["2"] });

    await userEvent.click(screen.getByRole("option", { name: "Select all" }));

    expect(onChange).toHaveBeenLastCalledWith(["2", "1", "3"]);
  });

  it("deselects all values when all of them are checked", async () => {
    const { onChange } = setup({ selectedValues: ["1", "2", "3"] });

    await userEvent.click(screen.getByRole("option", { name: "Select all" }));

    expect(onChange).toHaveBeenLastCalledWith([]);
  });

  describe("more values than the list shows", () => {
    const MANY_OPTIONS = Array.from(
      { length: 1000 },
      (_, index): CheckboxValueOption => ({
        value: String(index),
        label: `Company ${index}`,
      }),
    );
    const ALL_VALUES = MANY_OPTIONS.map(({ value }) => value);

    it("shows only the first values", () => {
      setup({ options: MANY_OPTIONS });

      expect(getOptionLabels()).toEqual(
        MANY_OPTIONS.slice(0, VALUES_LIMIT).map(({ label }) => label),
      );
    });

    it("searches all values, not only the visible ones", () => {
      setup({ options: MANY_OPTIONS, query: "company 999" });

      expect(getOptionLabels()).toEqual(["Company 999"]);
    });

    it("limits the matches of a broad search", () => {
      setup({ options: MANY_OPTIONS, query: "company" });

      expect(getOptionLabels()).toHaveLength(VALUES_LIMIT);
    });

    it("keeps a value found by search visible once the search is cleared", () => {
      const { update } = setup({ options: MANY_OPTIONS, query: "company 999" });

      update({ query: "", selectedValues: ["999"] });

      expect(screen.getByRole("option", { name: "Company 999" })).toBeChecked();
    });

    it("shows every checked value on top of the limit", () => {
      const selectedValues = ALL_VALUES.slice(-2 * VALUES_LIMIT);
      setup({ options: MANY_OPTIONS, selectedValues });

      expect(screen.getAllByRole("option", { checked: true })).toHaveLength(
        selectedValues.length,
      );
      expect(getOptionLabels()).toHaveLength(
        selectedValues.length + VALUES_LIMIT,
      );
    });

    it("keeps an unchecked value in the list", () => {
      const { update } = setup({ options: MANY_OPTIONS });

      update({ selectedValues: ["500"] });
      update({ selectedValues: [] });

      expect(
        screen.getByRole("option", { name: "Company 500" }),
      ).not.toBeChecked();
    });

    it("toggles the same value again on the second Enter", () => {
      const { onChange, pressKey, update } = setup({ options: MANY_OPTIONS });
      update({ selectedValues: ["500", "999"] });

      pressKey("ArrowUp");
      pressKey("ArrowUp");
      pressKey("Enter");
      expect(onChange).toHaveBeenLastCalledWith(["999"]);
      update({ selectedValues: ["999"] });

      pressKey("Enter");
      expect(onChange).toHaveBeenLastCalledWith(["999", "500"]);
    });

    it("shows Select all only when every value fits", () => {
      const { update } = setup({
        options: MANY_OPTIONS.slice(0, VALUES_LIMIT),
      });

      expect(
        screen.getByRole("option", { name: "Select all" }),
      ).toBeInTheDocument();

      update({ options: MANY_OPTIONS.slice(0, VALUES_LIMIT + 1) });

      expect(
        screen.queryByRole("option", { name: "Select all" }),
      ).not.toBeInTheDocument();
    });
  });

  describe("keys", () => {
    it("toggles the first match on Enter while searching", () => {
      const { onChange, pressKey } = setup({ query: "fa" });

      expect(pressKey("Enter")).toBe(true);

      expect(onChange).toHaveBeenLastCalledWith(["3"]);
    });

    it("leaves Enter to the host when nothing is typed", () => {
      const { onChange, pressKey } = setup();

      expect(pressKey("Enter")).toBe(false);

      expect(onChange).not.toHaveBeenCalled();
    });

    it("moves the highlight with the arrow keys", () => {
      const { onChange, pressKey } = setup({ query: "a" });

      expect(pressKey("ArrowDown")).toBe(true);
      expect(pressKey("ArrowDown")).toBe(true);
      expect(pressKey("ArrowUp")).toBe(true);
      pressKey("Enter");

      expect(onChange).toHaveBeenLastCalledWith(["2"]);
    });

    it("highlights the first match again as the typed text changes", () => {
      const { onChange, pressKey, update } = setup({ query: "a" });

      pressKey("ArrowDown");
      update({ query: "am" });

      expect(pressKey("Enter")).toBe(true);
      expect(onChange).toHaveBeenCalledTimes(1);
      expect(onChange).toHaveBeenLastCalledWith(["1"]);
    });

    it("highlights the first match again when new results arrive for the same text", () => {
      const { onChange, pressKey, update } = setup({ query: "a" });

      pressKey("ArrowDown");
      update({
        options: [{ value: "4", label: "Alphabet" }, ...OPTIONS],
      });

      expect(pressKey("Enter")).toBe(true);
      expect(onChange).toHaveBeenCalledTimes(1);
      expect(onChange).toHaveBeenLastCalledWith(["4"]);
    });

    it("leaves Enter to the host once the typed text is cleared", () => {
      const { onChange, pressKey, update } = setup({ query: "fa" });

      update({ query: "" });

      expect(pressKey("Enter")).toBe(false);
      expect(onChange).not.toHaveBeenCalled();
    });

    it("leaves Enter to the host once nothing matches the typed text", () => {
      const { onChange, pressKey, update } = setup({ query: "ap" });

      update({ query: "apx" });

      expect(pressKey("Enter")).toBe(false);
      expect(onChange).not.toHaveBeenCalled();
    });

    it("checks every value with Enter on Select all", () => {
      const { onChange, pressKey } = setup();

      expect(pressKey("ArrowDown")).toBe(true);
      expect(pressKey("Enter")).toBe(true);

      expect(onChange).toHaveBeenCalledTimes(1);
      expect(onChange).toHaveBeenLastCalledWith(["1", "2", "3"]);
    });

    it("keeps the highlight on Enter, so the arrow keys continue from the toggled row", () => {
      const { onChange, pressKey, update } = setup();

      pressKey("ArrowDown");
      pressKey("ArrowDown");
      expect(pressKey("Enter")).toBe(true);
      expect(onChange).toHaveBeenLastCalledWith(["1"]);
      update({ selectedValues: ["1"] });

      pressKey("ArrowDown");
      expect(pressKey("Enter")).toBe(true);
      expect(onChange).toHaveBeenCalledTimes(2);
      expect(onChange).toHaveBeenLastCalledWith(["1", "2"]);
    });

    it("clears the highlight on a click", async () => {
      const { onChange, pressKey } = setup();

      pressKey("ArrowDown");
      await userEvent.click(screen.getByRole("option", { name: "Apple" }));

      expect(pressKey("Enter")).toBe(false);
      expect(onChange).toHaveBeenCalledTimes(1);
      expect(onChange).toHaveBeenLastCalledWith(["2"]);
    });

    it("does not highlight a hovered row", async () => {
      const { onChange, pressKey } = setup();

      await userEvent.hover(screen.getByRole("option", { name: "Apple" }));

      expect(pressKey("Enter")).toBe(false);
      expect(onChange).not.toHaveBeenCalled();
    });

    it("leaves other keys to the host", () => {
      const { pressKey } = setup({ query: "a" });

      expect(pressKey("Tab")).toBe(false);
      expect(pressKey(",")).toBe(false);
    });
  });
});
