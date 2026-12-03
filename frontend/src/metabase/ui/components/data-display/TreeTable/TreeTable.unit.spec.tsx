import type { Row, RowSelectionState } from "@tanstack/react-table";
import { queryAllByAttribute } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { createContext, useCallback, useContext, useState } from "react";

import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { MEASUREMENT_ROOT_CLASSNAME } from "metabase/utils/measure-container";
import { defer } from "metabase/utils/promise";

import { TreeTable } from "./TreeTable";
import { useTreeTableInstance } from "./hooks";
import type { RenderRowLink, TreeNodeData, TreeTableColumnDef } from "./types";

interface TestNode extends TreeNodeData {
  id: string;
  name: string;
}

const DATA: TestNode[] = [
  { id: "1", name: "Orders" },
  { id: "2", name: "People" },
];

const SORTABLE_COLUMNS: TreeTableColumnDef<TestNode>[] = [
  {
    id: "name",
    header: "Name",
    enableSorting: true,
    accessorFn: (node) => node.name,
    cell: ({ row }) => <span>{row.original.name}</span>,
  },
];

const getNodeId = (node: TestNode) => node.id;

const getRowProps = (row: Row<TestNode>) => ({
  "data-testid": `row-${row.original.id}`,
});

interface SetupOpts {
  columns?: TreeTableColumnDef<TestNode>[];
  onRowActivate?: (row: { original: TestNode }) => void;
  isStatic?: boolean;
  renderRowLink?: RenderRowLink<TestNode>;
}

function setup({
  columns = SORTABLE_COLUMNS,
  onRowActivate,
  isStatic = false,
  renderRowLink,
}: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 200, height: 40 });

  function Container() {
    const instance = useTreeTableInstance<TestNode>({
      data: DATA,
      columns,
      getNodeId,
      manualSorting: true,
      onRowActivate,
    });

    return (
      <TreeTable
        instance={instance}
        hierarchical={false}
        ariaLabel="Test table"
        static={isStatic}
        getRowProps={getRowProps}
        renderRowLink={renderRowLink}
      />
    );
  }

  renderWithProviders(<Container />);
}

function setupSelection() {
  mockGetBoundingClientRect({ width: 200, height: 40 });

  function SelectionContainer() {
    const [rowSelection, setRowSelection] = useState<RowSelectionState>({});
    const handleRowClick = useCallback(() => {}, []);
    const instance = useTreeTableInstance<TestNode>({
      data: DATA,
      columns: SORTABLE_COLUMNS,
      getNodeId,
      enableRowSelection: true,
      rowSelection,
      onRowSelectionChange: setRowSelection,
    });

    return (
      <TreeTable
        instance={instance}
        hierarchical={false}
        showCheckboxes
        ariaLabel="Test table"
        onRowClick={handleRowClick}
        getRowProps={getRowProps}
      />
    );
  }

  renderWithProviders(<SelectionContainer />);
}

describe("TreeTable auto sizing", () => {
  const columns: TreeTableColumnDef<TestNode>[] = [
    {
      id: "name",
      header: "Name",
      width: "auto",
      accessorFn: (node) => node.name,
    },
  ];
  const shortRows = [{ id: "1", name: "Orders" }];
  const widerRows = [{ id: "1", name: "Much longer order title" }];

  function LayoutTable({ data }: { data: TestNode[] }) {
    const instance = useTreeTableInstance({ data, columns, getNodeId });
    return <TreeTable instance={instance} hierarchical={false} />;
  }

  function mockIntrinsicWidths() {
    const NativeResizeObserver = window.ResizeObserver;
    const resize = jest
      .spyOn(window, "ResizeObserver")
      .mockImplementation((callback) => {
        const observer = new NativeResizeObserver(callback);
        observer.observe = () => callback([], observer);
        return observer;
      });
    const clientWidth = jest
      .spyOn(HTMLElement.prototype, "clientWidth", "get")
      .mockReturnValue(800);
    const rectangles = jest
      .spyOn(HTMLElement.prototype, "getBoundingClientRect")
      .mockImplementation(function (this: HTMLElement) {
        if (this.hasAttribute("data-measure-cell")) {
          return new DOMRect(
            0,
            0,
            this.textContent?.startsWith("Much longer") ? 360 : 80,
            40,
          );
        }
        return new DOMRect(
          0,
          0,
          this.hasAttribute("data-measure-header") ? 40 : 800,
          40,
        );
      });
    return () => {
      rectangles.mockRestore();
      clientWidth.mockRestore();
      resize.mockRestore();
    };
  }

  it("widens the column when its content changes without changing the row count", async () => {
    const restoreWidths = mockIntrinsicWidths();
    try {
      const { rerender } = renderWithProviders(
        <LayoutTable data={shortRows} />,
      );
      const header = await screen.findByRole("columnheader", { name: "Name" });
      await waitFor(() => expect(header).toHaveStyle({ width: "120px" }));

      rerender(<LayoutTable data={widerRows} />);
      expect(
        screen.getByRole("gridcell", { name: "Much longer order title" }),
      ).toBeVisible();
      await waitFor(() => expect(header).toHaveStyle({ width: "400px" }));
    } finally {
      restoreWidths();
    }
  });

  it("removes a suspended measurement when newer table data arrives", async () => {
    const restoreWidths = mockIntrinsicWidths();
    const nextRows = [...widerRows, { id: "2", name: "People" }];
    const pending = defer<void>();
    const VisibleTable = createContext(false);

    function NameCell({ text }: { text: string }) {
      const visible = useContext(VisibleTable);
      if (!visible && text === "Orders") {
        throw pending.promise;
      }
      return text;
    }

    const suspendingColumns: TreeTableColumnDef<TestNode>[] = [
      {
        ...columns[0],
        id: "name",
        cell: ({ row }) => <NameCell text={row.original.name} />,
      },
    ];
    function ResizingTable({ data }: { data: TestNode[] }) {
      const instance = useTreeTableInstance({
        data,
        columns: suspendingColumns,
        getNodeId,
      });
      return (
        <VisibleTable.Provider value>
          <TreeTable instance={instance} hierarchical={false} />
        </VisibleTable.Provider>
      );
    }

    const queryMeasurementRoots = () =>
      queryAllByAttribute("class", document.body, MEASUREMENT_ROOT_CLASSNAME);
    try {
      const { rerender } = renderWithProviders(
        <ResizingTable data={shortRows} />,
      );
      const header = await screen.findByRole("columnheader", { name: "Name" });
      expect(queryMeasurementRoots()).toHaveLength(1);

      rerender(<ResizingTable data={nextRows} />);
      await waitFor(() => expect(header).toHaveStyle({ width: "400px" }));
      await waitFor(() => expect(queryMeasurementRoots()).toHaveLength(0));
    } finally {
      restoreWidths();
    }
  });
});

describe("TreeTable keyboard interaction", () => {
  it("does not activate a previously keyboard-focused row when Enter sorts a column header", async () => {
    const onRowActivate = jest.fn();
    setup({ onRowActivate });

    const grid = screen.getByRole("treegrid", { name: "Test table" });
    grid.focus();
    await userEvent.keyboard("{ArrowDown}");

    const header = screen.getByRole("columnheader", { name: "Name" });
    header.focus();
    await userEvent.keyboard("{Enter}");

    expect(header).toHaveAttribute("aria-sort", "ascending");
    expect(onRowActivate).not.toHaveBeenCalled();
  });
});

describe("TreeTable static mode", () => {
  it("does not mark a clicked row as active", async () => {
    setup({ isStatic: true });

    const row = screen.getByTestId("row-1");
    await userEvent.click(row);

    expect(row).not.toHaveAttribute("data-keyboard-active");
    expect(row).toHaveAttribute("aria-selected", "false");
    expect(row).not.toHaveFocus();
  });

  it("does not move keyboard focus through rows", async () => {
    const onRowActivate = jest.fn();
    setup({ isStatic: true, onRowActivate });

    const grid = screen.getByRole("treegrid", { name: "Test table" });
    grid.focus();
    await userEvent.keyboard("{ArrowDown}{Enter}");

    expect(screen.getByTestId("row-1")).not.toHaveAttribute(
      "data-keyboard-active",
    );
    expect(onRowActivate).not.toHaveBeenCalled();
  });

  it("does not wrap rows in links", async () => {
    setup({
      isStatic: true,
      renderRowLink: (row, props) => (
        <a href={`/items/${row.original.id}`} {...props} />
      ),
    });

    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    await userEvent.tab();
    expect(screen.getByTestId("row-1")).not.toHaveFocus();
  });

  it("keeps controls inside cells reachable by keyboard and click", async () => {
    const onAction = jest.fn<void, [string]>();
    const columns: TreeTableColumnDef<TestNode>[] = [
      {
        id: "name",
        header: "Name",
        enableSorting: false,
        cell: ({ row }) => <span>{row.original.name}</span>,
      },
      {
        id: "action",
        header: "",
        enableSorting: false,
        cell: ({ row }) => (
          <button onClick={() => onAction(row.original.id)}>Open</button>
        ),
      },
    ];
    setup({ isStatic: true, columns });

    await userEvent.tab();
    expect(
      within(screen.getByTestId("row-1")).getByRole("button", {
        name: "Open",
      }),
    ).toHaveFocus();

    await userEvent.click(
      within(screen.getByTestId("row-2")).getByRole("button", {
        name: "Open",
      }),
    );
    expect(onAction).toHaveBeenCalledTimes(1);
    expect(onAction).toHaveBeenCalledWith("2");
  });
});

describe("TreeTable row selection", () => {
  // Every other prop the memoized row receives is stable here, so only the selection change itself can update it
  it("checks a row's checkbox when the row is selected", async () => {
    setupSelection();

    const row = await screen.findByTestId("row-1");
    await userEvent.click(within(row).getByRole("checkbox"));

    expect(within(row).getByRole("checkbox")).toBeChecked();
    expect(
      within(screen.getByTestId("row-2")).getByRole("checkbox"),
    ).not.toBeChecked();
  });
});
