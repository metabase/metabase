import { act, fireEvent, render, screen } from "__support__/ui";
import type { ITreeNodeItem } from "metabase/common/components/tree/types";
import { SEARCH_DEBOUNCE_DURATION } from "metabase/utils/constants";

import { FilterableTree } from "./FilterableTree";

const itemGroups = [
  [
    {
      id: 1,
      name: "Item 1 in Group 1",
      icon: "group" as const,
    },
    {
      id: 2,
      name: "Item 2 in Group 1",
      icon: "group" as const,
    },
  ],
  [
    {
      id: 3,
      name: "Item 1 in Group 2",
      icon: "group" as const,
    },
    {
      id: 4,
      name: "Item 2 in Group 2",
      icon: "group" as const,
      children: [
        {
          id: 5,
          name: "Child Item 3 in Group 3",
          icon: "group" as const,
        },
      ],
    },
  ],
].map((items, index) => ({ id: `group-${index}`, items }));

const placeholder = "Search for an item";

const setup = () => {
  render(
    <FilterableTree
      itemGroups={itemGroups}
      placeholder={placeholder}
      onSelect={jest.fn()}
    />,
  );

  const filterInput = screen.getByPlaceholderText(placeholder);

  return { filterInput };
};

describe("FilterableTree", () => {
  beforeAll(() => {
    jest.useFakeTimers();
  });

  it("keeps focus on a surviving group when an earlier group disappears", () => {
    const onSelect = jest.fn<void, [ITreeNodeItem]>();
    const { rerender } = render(
      <FilterableTree
        itemGroups={itemGroups}
        placeholder={placeholder}
        onSelect={onSelect}
      />,
    );
    const itemName = /Item 1 in Group 2/;
    screen.getByRole("menuitem", { name: itemName }).focus();

    rerender(
      <FilterableTree
        itemGroups={itemGroups.slice(1)}
        placeholder={placeholder}
        onSelect={onSelect}
      />,
    );

    expect(screen.getByRole("menuitem", { name: itemName })).toHaveFocus();
  });

  it("allows to filter tree items", () => {
    const { filterInput } = setup();

    fireEvent.change(filterInput, { target: { value: "Item 1" } });

    act(() => {
      jest.advanceTimersByTime(SEARCH_DEBOUNCE_DURATION);
    });
    expect(screen.getAllByRole("menuitem")).toHaveLength(2);

    expect(screen.getByText("Item 1 in Group 1")).toBeInTheDocument();
    expect(screen.getByText("Item 1 in Group 2")).toBeInTheDocument();
  });

  it("allows to filter nested tree items", () => {
    const { filterInput } = setup();

    fireEvent.change(filterInput, { target: { value: "Item 3" } });

    act(() => {
      jest.advanceTimersByTime(SEARCH_DEBOUNCE_DURATION);
    });
    expect(screen.getByRole("menuitem")).toBeInTheDocument();
    expect(screen.getByText("Child Item 3 in Group 3")).toBeInTheDocument();
  });
});
