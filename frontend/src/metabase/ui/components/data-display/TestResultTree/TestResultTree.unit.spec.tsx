import userEvent from "@testing-library/user-event";
import { createRef } from "react";

import { renderWithProviders, screen } from "__support__/ui";

import { TestResultTree } from "./TestResultTree";

describe("TestResultTree", () => {
  it("exposes the nested group's disclosure for focus when its parent reopens", async () => {
    const disclosureRef = createRef<HTMLButtonElement>();
    renderWithProviders(
      <TestResultTree
        labels={{
          tree: "Results",
          name: "Test",
          status: "Status",
          duration: "Duration",
          message: "Message",
        }}
        rows={[
          {
            id: "root",
            name: "Questions",
            children: [
              { id: "first", name: "Sales", note: "No tests" },
              { id: "second", name: "Orders", disclosureRef, note: "No tests" },
            ],
          },
        ]}
      />,
    );
    const parent = screen.getByRole("button", { name: "Questions" });
    await userEvent.click(parent);
    expect(disclosureRef.current).toBeNull();
    await userEvent.click(parent);
    disclosureRef.current?.focus();
    expect(
      screen.getByRole("button", { name: "Orders", expanded: true }),
    ).toHaveFocus();
  });

  it("keeps disclosure, selection, navigation and run actions independent", async () => {
    const onRun = jest.fn<void, []>();
    const onSelect = jest.fn<void, []>();
    const onNavigate = jest.fn<void, []>();
    renderWithProviders(
      <TestResultTree
        labels={{
          tree: "Results",
          name: "Test",
          status: "Status",
          duration: "Duration",
          message: "Message",
          change: "Change",
        }}
        rows={[
          {
            id: "root",
            name: "Orders",
            icon: "folder",
            count: "1 test",
            outcomes: ["failed"],
            run: { label: "Run orders", onRun },
            children: [
              {
                id: "1",
                name: "Totals",
                status: "Failed",
                outcome: "failed",
                duration: "3 ms",
                message: "Mismatch",
                change: "New",
                action: { kind: "select", current: true, onSelect },
                result: { href: "#result", onNavigate },
              },
            ],
          },
        ]}
      />,
    );
    await userEvent.click(screen.getByRole("button", { name: "Run orders" }));
    expect(onRun).toHaveBeenCalledTimes(1);
    const title = screen.getByRole("button", { name: "Totals" });
    expect(title).toHaveAttribute("aria-current", "true");
    await userEvent.click(title);
    expect(onSelect).toHaveBeenCalledTimes(1);
    expect(onNavigate).not.toHaveBeenCalled();
    const result = screen.getByRole("link", { name: "Failed" });
    expect(result).toHaveAccessibleDescription("Totals");
    await userEvent.click(result);
    expect(onNavigate).toHaveBeenCalledTimes(1);
    expect(onSelect).toHaveBeenCalledTimes(1);
    const group = screen.getByRole("button", { name: /Orders/ });
    expect(group).toHaveAccessibleName(/0\/1 passed.*1 test failed/);
    await userEvent.click(group);
    expect(group).toHaveAttribute("aria-expanded", "false");
    expect(screen.queryByText("Totals")).not.toBeInTheDocument();
    await userEvent.click(group);
    expect(screen.getByText("Mismatch")).toBeVisible();
    expect(screen.getByText("New")).toBeVisible();
    expect(screen.getByText("3 ms")).toBeVisible();
  });
});
