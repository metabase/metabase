import userEvent from "@testing-library/user-event";

import { act, render, screen } from "__support__/ui";
import { getParameterFieldInfo } from "metabase-lib/v1/parameters/utils/parameter-fields";
import type {
  ColumnSettings,
  Field,
  FieldValue,
  RowValue,
} from "metabase-types/api";

import { Value as ValueComponent } from "../../Value";

import { SingleSelectListField } from "./index";

const value: RowValue[] = [];
const firstOption = "AK";
const secondOption = "AL";
const options: FieldValue[] = [[firstOption], [secondOption]];
const fields: Field[] = [];
const formatOptions = {};

function showRemapping(fields: Field[]) {
  return fields.length === 1;
}

function renderValue(
  fields: Field[],
  formatOptions: Partial<ColumnSettings>,
  value: unknown,
) {
  return (
    <ValueComponent
      value={value}
      field={fields[0] != null ? getParameterFieldInfo(fields[0]) : undefined}
      maximumFractionDigits={20}
      remap={showRemapping(fields)}
      {...formatOptions}
      {...options}
    />
  );
}

function setup(opts = {}) {
  const onChange = jest.fn();
  const onSearchChange = jest.fn();

  const { unmount } = render(
    <SingleSelectListField
      onChange={onChange}
      onSearchChange={onSearchChange}
      value={value}
      options={options}
      optionRenderer={(option) => renderValue(fields, formatOptions, option[0])}
      {...opts}
    />,
  );

  return {
    onChange,
    onSearchChange,
    unmount,
  };
}

describe("SingleSelectListField", () => {
  it("displays search input", () => {
    setup();

    expect(screen.getByPlaceholderText("Find...")).toBeInTheDocument();
  });

  it("displays options", () => {
    setup({ alwaysShowOptions: true });

    expect(screen.getByText(firstOption)).toBeInTheDocument();
    expect(screen.getByText(secondOption)).toBeInTheDocument();
  });

  it("should not create duplicate options for non-string values", () => {
    setup({ value: [true, false], options: [[true], [false]] });
    expect(screen.getAllByText("true")).toHaveLength(1);
    expect(screen.getAllByText("false")).toHaveLength(1);
  });

  it("should not create duplicate options when searching with non-string values", async () => {
    jest.useFakeTimers();
    try {
      const { unmount } = setup({ value: [], options: [[true], [false]] });
      try {
        const input = screen.getByPlaceholderText("Find...");
        await userEvent.type(input, "false", {
          advanceTimers: jest.advanceTimersByTime,
        });
        expect(input).toHaveValue("false");
        await act(() => jest.advanceTimersByTimeAsync(99));
        expect(screen.getByText("true")).toBeInTheDocument();
        expect(screen.getAllByText("false")).toHaveLength(1);
        await act(() => jest.advanceTimersByTimeAsync(1));
        expect(screen.queryByText("true")).not.toBeInTheDocument();
        expect(screen.getAllByText("false")).toHaveLength(1);
      } finally {
        unmount();
      }
    } finally {
      jest.useRealTimers();
    }
  });

  it("should not create duplicate options on pressing Enter for non-string values", async () => {
    setup({ value: [], options: [[true], [false]] });
    const input = screen.getByPlaceholderText("Find...");
    await userEvent.type(input, "false{enter}");
    expect(screen.getAllByText("true")).toHaveLength(1);
    expect(screen.getAllByText("false")).toHaveLength(1);
  });
});
