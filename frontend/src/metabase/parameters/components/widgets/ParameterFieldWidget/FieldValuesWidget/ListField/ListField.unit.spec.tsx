import userEvent from "@testing-library/user-event";
import type { JSX } from "react";

import {
  act,
  fireEvent,
  renderWithProviders,
  screen,
  waitFor,
} from "__support__/ui";
import type { RowValue } from "metabase-types/api";
import { PRODUCT_CATEGORY_VALUES } from "metabase-types/api/mocks/presets";

import { ListField } from "./ListField";
import type { Option } from "./types";

type SetupOpts = {
  value?: RowValue[];
  options?: Option[];
  optionRenderer?: (option: Option) => JSX.Element;
  placeholder?: string;
  isDashboardFilter?: boolean;
};

function setup({
  value = [],
  options = [],
  optionRenderer = ([value]) => <>{value}</>,
  placeholder = "Search the list",
  isDashboardFilter,
}: SetupOpts) {
  const onChange = jest.fn();

  renderWithProviders(
    <ListField
      value={value}
      options={options}
      optionRenderer={optionRenderer}
      placeholder={placeholder}
      isDashboardFilter={isDashboardFilter}
      onChange={onChange}
    />,
  );

  return { onChange };
}

describe("ListField", () => {
  const allOptions = PRODUCT_CATEGORY_VALUES.values;
  const allValues = allOptions.map(([value]) => String(value));

  it("should allow to select all options", async () => {
    const { onChange } = setup({
      value: [],
      options: allOptions,
    });

    const checkbox = screen.getByLabelText("Select all");
    expect(checkbox).not.toBeChecked();
    await userEvent.click(checkbox);

    expect(onChange).toHaveBeenCalledWith(allValues);
  });

  it("should allow to select all options when some are selected", async () => {
    const { onChange } = setup({
      value: [allValues[0]],
      options: allOptions,
    });

    const checkbox = screen.getByLabelText("Select all");
    expect(checkbox).not.toBeChecked();
    await userEvent.click(checkbox);

    expect(onChange).toHaveBeenCalledWith(allValues);
  });

  it("keeps the focused option when a pending search filters earlier rows", async () => {
    jest.useFakeTimers();
    try {
      const { onChange } = setup({ options: allOptions });
      const user = userEvent.setup({ advanceTimers: jest.advanceTimersByTime });
      fireEvent.change(screen.getByPlaceholderText("Search the list"), {
        target: { value: "get" },
      });
      expect(
        screen.getByRole("checkbox", { name: "Doohickey" }),
      ).toBeInTheDocument();
      const gadget = screen.getByRole("checkbox", { name: "Gadget" });
      gadget.focus();

      await act(async () => jest.advanceTimersByTimeAsync(200));
      expect(
        screen.queryByRole("checkbox", { name: "Doohickey" }),
      ).not.toBeInTheDocument();
      expect(screen.getByRole("checkbox", { name: "Gadget" })).toHaveFocus();
      await user.keyboard(" ");
      expect(onChange).toHaveBeenCalledWith(["Gadget"]);
    } finally {
      jest.useRealTimers();
    }
  });

  it("should allow to select only visible options after search", async () => {
    const { onChange } = setup({
      value: ["Doohickey", "Gadget"],
      options: allOptions,
    });

    await userEvent.type(screen.getByPlaceholderText("Search the list"), "get");
    expect(screen.getByLabelText("Gadget")).toBeInTheDocument();
    expect(screen.getByLabelText("Widget")).toBeInTheDocument();

    await waitFor(() =>
      expect(screen.queryByLabelText("Gizmo")).not.toBeInTheDocument(),
    );
    await waitFor(() =>
      expect(screen.queryByLabelText("Doohickey")).not.toBeInTheDocument(),
    );

    const checkbox = screen.getByLabelText("Select these");
    expect(checkbox).not.toBeChecked();
    await userEvent.click(checkbox);
    expect(onChange).toHaveBeenCalledWith(["Doohickey", "Gadget", "Widget"]);
    expect(screen.getByLabelText("Gadget")).toBeChecked();
    expect(screen.getByLabelText("Widget")).toBeChecked();
  });

  it("should allow to deselect all options", async () => {
    const { onChange } = setup({
      value: allValues,
      options: allOptions,
    });

    const checkbox = screen.getByLabelText("Select all");
    expect(checkbox).toBeChecked();
    await userEvent.click(checkbox);

    expect(onChange).toHaveBeenCalledWith([]);
  });

  it("should allow to deselect all options after search", async () => {
    const { onChange } = setup({
      value: ["Doohickey", "Gadget", "Widget"],
      options: allOptions,
    });

    await userEvent.type(
      screen.getByPlaceholderText("Search the list"),
      "Gadget",
    );
    expect(screen.getByLabelText("Gadget")).toBeInTheDocument();

    await waitFor(() =>
      expect(screen.queryByLabelText("Widget")).not.toBeInTheDocument(),
    );

    const checkbox = screen.getByLabelText("Select these");
    expect(checkbox).toBeChecked();
    await userEvent.click(checkbox);
    expect(onChange).toHaveBeenCalledWith(["Doohickey", "Widget"]);
    expect(screen.getByLabelText("Gadget")).not.toBeChecked();
  });

  it("should not show the toggle all checkbox when search results are empty", async () => {
    setup({
      value: [],
      options: allOptions,
    });
    await userEvent.type(
      screen.getByPlaceholderText("Search the list"),
      "Invalid",
    );
    await waitFor(() =>
      expect(screen.queryByLabelText("Select all")).not.toBeInTheDocument(),
    );
    await waitFor(() =>
      expect(screen.queryByLabelText("Select all")).not.toBeInTheDocument(),
    );
  });

  it.each<RowValue>([false, "false"])(
    "should render a selected boolean option once and checked when the value is %p (metabase#45877)",
    (selectedValue) => {
      setup({
        value: [selectedValue],
        options: [[true], [false]],
        optionRenderer: ([value]) => <span>{String(value)}</span>,
      });

      expect(screen.getAllByTestId("true-filter-value")).toHaveLength(1);
      expect(screen.getAllByTestId("false-filter-value")).toHaveLength(1);
      expect(screen.getByRole("checkbox", { name: "true" })).not.toBeChecked();
      expect(screen.getByRole("checkbox", { name: "false" })).toBeChecked();
    },
  );

  it("should not create duplicate options on pressing Enter for non-string values", async () => {
    setup({
      value: [],
      options: [[true], [false]],
      placeholder: "Find...",
      optionRenderer: ([value]) => <span>{String(value)}</span>,
    });
    const input = screen.getByPlaceholderText("Find...");
    await userEvent.type(input, "false");
    expect(screen.getAllByText("false")).toHaveLength(1);
  });
});
