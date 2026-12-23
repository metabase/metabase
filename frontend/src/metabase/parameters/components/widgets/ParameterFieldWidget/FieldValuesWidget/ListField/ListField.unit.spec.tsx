import userEvent from "@testing-library/user-event";
import type { JSX } from "react";

import { act, renderWithProviders, screen } from "__support__/ui";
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

  const { unmount } = renderWithProviders(
    <ListField
      value={value}
      options={options}
      optionRenderer={optionRenderer}
      placeholder={placeholder}
      isDashboardFilter={isDashboardFilter}
      onChange={onChange}
    />,
  );

  return { onChange, unmount };
}

const withListClock = async (
  options: SetupOpts,
  check: (onChange: jest.Mock) => Promise<void>,
) => {
  jest.useFakeTimers();
  try {
    const { unmount, onChange } = setup(options);
    try {
      await check(onChange);
    } finally {
      unmount();
    }
  } finally {
    jest.useRealTimers();
  }
};

const hoverlessInputOptions = { advanceTimers: jest.advanceTimersByTime };

const typeAndReachSearchBoundary = async (
  query: string,
  staleOption: string,
) => {
  const input = screen.getByPlaceholderText("Search the list");
  await userEvent.type(input, query, hoverlessInputOptions);
  expect(input).toHaveValue(query);
  await act(() => jest.advanceTimersByTimeAsync(99));
  expect(screen.getByLabelText("Select all")).toBeInTheDocument();
  expect(screen.getByLabelText(staleOption)).toBeInTheDocument();
  await act(() => jest.advanceTimersByTimeAsync(1));
};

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

  it("should allow to select only visible options after search", async () => {
    await withListClock(
      { value: ["Doohickey", "Gadget"], options: allOptions },
      async (onChange) => {
        await typeAndReachSearchBoundary("get", "Gizmo");
        expect(screen.queryByLabelText("Gizmo")).not.toBeInTheDocument();
        expect(screen.queryByLabelText("Doohickey")).not.toBeInTheDocument();
        expect(screen.getByLabelText("Gadget")).toBeInTheDocument();
        expect(screen.getByLabelText("Widget")).toBeInTheDocument();
        expect(screen.getAllByRole("checkbox")).toHaveLength(3);
        expect(onChange).not.toHaveBeenCalled();

        const checkbox = screen.getByLabelText("Select these");
        expect(checkbox).not.toBeChecked();
        await userEvent.click(checkbox, hoverlessInputOptions);
        expect(onChange).toHaveBeenCalledWith([
          "Doohickey",
          "Gadget",
          "Widget",
        ]);
        expect(onChange).toHaveBeenCalledTimes(1);
        expect(screen.getByLabelText("Gadget")).toBeChecked();
        expect(screen.getByLabelText("Widget")).toBeChecked();
      },
    );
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
    await withListClock(
      { value: ["Doohickey", "Gadget", "Widget"], options: allOptions },
      async (onChange) => {
        await typeAndReachSearchBoundary("Gadget", "Widget");
        expect(screen.queryByLabelText("Widget")).not.toBeInTheDocument();
        expect(screen.getByLabelText("Gadget")).toBeInTheDocument();
        expect(screen.getAllByRole("checkbox")).toHaveLength(2);
        expect(onChange).not.toHaveBeenCalled();

        const checkbox = screen.getByLabelText("Select these");
        expect(checkbox).toBeChecked();
        await userEvent.click(checkbox, hoverlessInputOptions);
        expect(onChange).toHaveBeenCalledWith(["Doohickey", "Widget"]);
        expect(onChange).toHaveBeenCalledTimes(1);
        expect(screen.getByLabelText("Gadget")).not.toBeChecked();
      },
    );
  });

  it("should not show the toggle all checkbox when search results are empty", async () => {
    await withListClock(
      { value: [], options: allOptions },
      async (onChange) => {
        await typeAndReachSearchBoundary("Invalid", "Gadget");
        expect(screen.queryByLabelText("Select all")).not.toBeInTheDocument();
        expect(screen.queryByLabelText("Select these")).not.toBeInTheDocument();
        expect(screen.queryAllByRole("checkbox")).toHaveLength(0);
        expect(screen.getByText("Didn't find anything")).toBeInTheDocument();
        expect(onChange).not.toHaveBeenCalled();
      },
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
