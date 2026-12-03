import userEvent from "@testing-library/user-event";

import { render, screen } from "__support__/ui";
import type { ClickBehavior } from "metabase-types/api";

import { ClickMappingsTargetWithSource } from "./ClickMappingsTargetWithSource";
import type { TargetItem } from "./types";

describe("ClickMappingsTargetWithSource", () => {
  it("removes the selected mapping from the keyboard without clearing other mappings", async () => {
    const target: TargetItem = {
      id: "category",
      name: "Category",
      target: { id: "category", type: "parameter" },
      sourceFilters: {
        column: () => true,
        parameter: () => true,
        userAttribute: () => true,
      },
    };
    const otherMapping = {
      id: "type",
      source: { id: "type-column", name: "Type", type: "column" },
      target: { id: "type", type: "parameter" },
    } as const;
    const updateSettings = jest.fn<void, [Partial<ClickBehavior>]>();
    render(
      <ClickMappingsTargetWithSource
        clickBehavior={{
          type: "crossfilter",
          parameterMapping: {
            category: {
              id: target.id,
              source: {
                id: "category-column",
                name: "Category",
                type: "column",
              },
              target: target.target,
            },
            type: otherMapping,
          },
        }}
        target={target}
        targetName="filter"
        updateSettings={updateSettings}
      />,
    );

    await userEvent.tab();
    expect(
      screen.getByRole("button", { name: "Remove mapping for Category" }),
    ).toHaveFocus();
    await userEvent.keyboard(" ");
    expect(updateSettings).toHaveBeenCalledWith({
      type: "crossfilter",
      parameterMapping: { type: otherMapping },
    });
  });
});
