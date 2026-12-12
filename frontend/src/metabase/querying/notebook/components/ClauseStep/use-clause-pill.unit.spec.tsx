import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";

import { type PillRename, useClausePill } from "./use-clause-pill";

type PillProps = {
  renameKeyTarget: "pill" | "pill-and-controls";
};

function Pill({ renameKeyTarget }: PillProps) {
  const rename: PillRename = {
    name: "Total",
    onStart: () => true,
    onRename: jest.fn(),
  };
  const { pillRef, isRenaming, handleKeyDown, pillProps } = useClausePill({
    isSelected: false,
    rename,
    renamedItem: "column",
    renameKeyTarget,
    onOpen: undefined,
  });
  return (
    <div
      ref={pillRef}
      role="group"
      aria-label="Total"
      tabIndex={0}
      {...pillProps}
      onKeyDown={handleKeyDown}
    >
      <span>{isRenaming ? "Renaming" : "Total"}</span>
      <button>Remove</button>
    </div>
  );
}

describe("useClausePill", () => {
  it("renames on F2 from a control inside the pill with pill-and-controls", async () => {
    render(<Pill renameKeyTarget="pill-and-controls" />);

    screen.getByRole("button", { name: "Remove" }).focus();
    await userEvent.keyboard("{F2}");

    expect(screen.getByText("Renaming")).toBeInTheDocument();
  });

  it("renames on F2 only from the pill itself with pill", async () => {
    render(<Pill renameKeyTarget="pill" />);

    screen.getByRole("button", { name: "Remove" }).focus();
    await userEvent.keyboard("{F2}");
    expect(screen.queryByText("Renaming")).not.toBeInTheDocument();

    screen.getByRole("group", { name: "Total" }).focus();
    await userEvent.keyboard("{F2}");
    expect(screen.getByText("Renaming")).toBeInTheDocument();
  });
});
