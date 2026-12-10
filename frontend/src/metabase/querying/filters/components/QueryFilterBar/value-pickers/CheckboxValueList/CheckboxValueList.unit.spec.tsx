import userEvent from "@testing-library/user-event";
import { type ReactNode, createRef } from "react";

import { act, renderWithProviders, screen, within } from "__support__/ui";

import { CheckboxValueList } from "./CheckboxValueList";
import type { CheckboxValueOption } from "./types";

const OPTIONS: CheckboxValueOption[] = [
  { value: "1", label: "Amazon" },
  { value: "2", label: "Apple" },
  { value: "3", label: "Facebook" },
];

type SetupOpts = {
  options?: CheckboxValueOption[];
  selectedValues?: string[];
  query?: string;
  topContent?: ReactNode;
};

const setup = ({
  options = OPTIONS,
  selectedValues = [],
  query = "",
  topContent,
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
      allowSelectAll
      topContent={topContent}
      emptyMessage={`No match for ${props.query.trim()}`}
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

  it("shows the top content above the options", () => {
    setup({ topContent: <div>Loading</div> });

    const [firstOption] = screen.getAllByRole("option");
    expect(
      screen.getByText("Loading").compareDocumentPosition(firstOption),
    ).toBe(Node.DOCUMENT_POSITION_FOLLOWING);
  });

  it("shows only the empty message when no option matches", () => {
    setup({ topContent: <div>Loading</div>, query: "xyz" });

    expect(screen.getByText("No match for xyz")).toBeInTheDocument();
    expect(screen.queryByText("Loading")).not.toBeInTheDocument();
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
