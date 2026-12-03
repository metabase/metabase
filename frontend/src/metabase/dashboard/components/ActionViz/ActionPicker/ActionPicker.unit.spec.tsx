import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";
import type { WritebackAction } from "metabase-types/api";
import { createMockQueryAction } from "metabase-types/api/mocks";

import { ActionPicker } from "./ActionPicker";

describe("ActionPicker", () => {
  it("shows the current action and allows selecting a different action with the keyboard", async () => {
    const model = { id: 12, name: "Inventory", database_id: 1 };
    const currentAction = createMockQueryAction({
      id: 1,
      name: "Add inventory",
      model_id: model.id,
      can_write: false,
    });
    const anotherAction = createMockQueryAction({
      id: 2,
      name: "Update inventory",
      model_id: model.id,
      can_write: false,
    });
    const onClick = jest.fn<void, [WritebackAction]>();
    renderWithProviders(
      <ActionPicker
        models={[model]}
        actions={[currentAction, anotherAction]}
        currentAction={currentAction}
        onClick={onClick}
      />,
    );

    await userEvent.tab();
    expect(
      screen.getByRole("button", {
        name: /Inventory.*chevron|chevron.*Inventory/i,
      }),
    ).toHaveFocus();
    await userEvent.tab();
    expect(screen.getByRole("button", { name: "Add inventory" })).toHaveFocus();
    expect(
      screen.getByRole("button", { name: "Add inventory", current: true }),
    ).toBeInTheDocument();
    await userEvent.tab();
    expect(
      screen.getByRole("button", { name: "Update inventory" }),
    ).toHaveFocus();
    await userEvent.keyboard("{Enter}");
    expect(onClick).toHaveBeenCalledTimes(1);
    expect(onClick).toHaveBeenCalledWith(anotherAction);
  });
});
