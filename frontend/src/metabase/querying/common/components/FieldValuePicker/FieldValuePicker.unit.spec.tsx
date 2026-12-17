import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";
import type { FieldValue } from "metabase-types/api";

import { FieldValuePicker } from "./FieldValuePicker";
import type { UseSearchFieldValuesArgs } from "./types";

jest.mock(
  "metabase/querying/common/components/FieldValuePicker/SearchValuePicker/constants",
  () => ({
    ...jest.requireActual(
      "metabase/querying/common/components/FieldValuePicker/SearchValuePicker/constants",
    ),
    SEARCH_DEBOUNCE: 0,
  }),
);

const STORED_VALUES: FieldValue[] = [["apple"], ["banana"]];
const SEARCH_RESULTS: FieldValue[] = [["zebra"]];

function setup({ canSearchOnServer }: { canSearchOnServer?: boolean }) {
  const searchArgs: UseSearchFieldValuesArgs[] = [];
  renderWithProviders(
    <FieldValuePicker
      values={[]}
      canListValues
      canSearchValues
      canSearchOnServer={canSearchOnServer}
      useGetFieldValues={() => ({
        data: { values: STORED_VALUES, has_more_values: true },
        isFetching: false,
        isLoading: false,
      })}
      useSearchFieldValues={(args) => {
        searchArgs.push(args);
        return {
          data: args.skip ? undefined : SEARCH_RESULTS,
          isFetching: false,
          isLoading: false,
        };
      }}
      useGetRemappedFieldValue={() => ({ isFetching: false, isLoading: false })}
      onChange={jest.fn()}
    />,
  );
  return { searchArgs };
}

describe("FieldValuePicker", () => {
  it("should search typed text on the server when canSearchOnServer is not given", async () => {
    const { searchArgs } = setup({});
    await userEvent.type(screen.getByLabelText("Filter value"), "z");
    expect(await screen.findByText("zebra")).toBeInTheDocument();
    expect(searchArgs).toContainEqual(
      expect.objectContaining({ value: "z", skip: false }),
    );
  });

  it("should not search typed text on the server when canSearchOnServer is false", async () => {
    const { searchArgs } = setup({ canSearchOnServer: false });
    await userEvent.type(screen.getByLabelText("Filter value"), "z");
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(screen.queryByText("zebra")).not.toBeInTheDocument();
    expect(searchArgs.every((args) => args.skip === true)).toBe(true);
  });
});
