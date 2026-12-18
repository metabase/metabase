import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";

import { useTreeTableInstance } from "../hooks";
import type { TreeNodeData, TreeTableColumnDef } from "../types";

import { TreeTableRow } from "./TreeTableRow";

interface TestNode extends TreeNodeData {
  id: string;
  name: string;
}

const DATA: TestNode[] = [{ id: "1", name: "Orders" }];

const COLUMNS: TreeTableColumnDef<TestNode>[] = [
  {
    id: "name",
    header: "Name",
    cell: ({ row }) => <span>{row.original.name}</span>,
  },
];

interface SetupOpts {
  isDisabled?: boolean;
  isSelectionDisabled?: boolean;
  enableRowSelection?: boolean;
  onCheckboxClick?: (index: number) => void;
}

function setup({
  isDisabled,
  isSelectionDisabled,
  enableRowSelection = true,
  onCheckboxClick,
}: SetupOpts = {}) {
  function RowContainer() {
    const instance = useTreeTableInstance({
      data: DATA,
      columns: COLUMNS,
      getNodeId: (node) => node.id,
      enableRowSelection,
    });
    const row = instance.rows[0];
    const selectedIds = Object.keys(instance.table.getState().rowSelection);

    return (
      <>
        <div data-testid="selected-ids">{selectedIds.join(",")}</div>
        <TreeTableRow
          row={row}
          rowIndex={0}
          virtualItemOrPinnedPosition="top"
          table={instance.table}
          columnWidths={instance.columnWidths}
          showCheckboxes
          showExpandButtons={false}
          indentWidth={20}
          activeRowId={null}
          selectedRowId={null}
          isExpanded={false}
          canExpand={false}
          measureElement={() => {}}
          isDisabled={isDisabled}
          isSelectionDisabled={isSelectionDisabled}
          onCheckboxClick={
            onCheckboxClick ? (_, index) => onCheckboxClick(index) : undefined
          }
          hierarchical={false}
        />
      </>
    );
  }

  renderWithProviders(<RowContainer />);
}

function getCheckboxWrapper() {
  // Cast to avoid additional checks in tests.
  return screen.getByRole("row").firstElementChild as HTMLElement;
}

describe("TreeTableRow checkbox wrapper", () => {
  it("does not fire onCheckboxClick when the row is disabled", async () => {
    const onCheckboxClick = jest.fn();
    setup({ isDisabled: true, onCheckboxClick });

    await userEvent.click(getCheckboxWrapper());

    expect(onCheckboxClick).not.toHaveBeenCalled();
  });

  it("does not toggle selection via the default path when the row is disabled", async () => {
    setup({ isDisabled: true });

    expect(screen.getByTestId("selected-ids")).toBeEmptyDOMElement();

    await userEvent.click(getCheckboxWrapper());

    expect(screen.getByTestId("selected-ids")).toBeEmptyDOMElement();
  });

  it("disables only the checkbox when the row's selection is disabled", async () => {
    const onCheckboxClick = jest.fn();
    setup({ isSelectionDisabled: true, onCheckboxClick });

    await userEvent.click(getCheckboxWrapper());

    expect(onCheckboxClick).not.toHaveBeenCalled();
    expect(screen.getByRole("checkbox")).toBeDisabled();
    expect(screen.getByRole("row")).not.toHaveAttribute("data-disabled");
  });

  it("fires onCheckboxClick on a wrapper click for an enabled row", async () => {
    const onCheckboxClick = jest.fn();
    setup({ onCheckboxClick });

    await userEvent.click(getCheckboxWrapper());

    expect(onCheckboxClick).toHaveBeenCalledWith(0);
  });

  it("toggles selection on a wrapper click for an enabled row", async () => {
    setup();

    expect(screen.getByTestId("selected-ids")).toBeEmptyDOMElement();

    await userEvent.click(getCheckboxWrapper());

    expect(screen.getByTestId("selected-ids")).toHaveTextContent("1");
  });

  it("does not fire onCheckboxClick when the row cannot be selected", async () => {
    const onCheckboxClick = jest.fn();
    setup({ enableRowSelection: false, onCheckboxClick });

    await userEvent.click(getCheckboxWrapper());

    expect(onCheckboxClick).not.toHaveBeenCalled();
  });
});
