import type * as DndKitCore from "@dnd-kit/core";
import type { DndContext, DragOverEvent } from "@dnd-kit/core";
import type { ComponentProps } from "react";

import { act, render, screen } from "__support__/ui";

import { MultiContainerDraggableContext } from "./MultiContainerDraggableContext";

type DragHandlers = Pick<
  ComponentProps<typeof DndContext>,
  "onDragStart" | "onDragOver" | "onDragCancel" | "onDragEnd"
>;
const mockDrag: DragHandlers = {};

jest.mock("@dnd-kit/core", () => {
  const core = jest.requireActual<typeof DndKitCore>("@dnd-kit/core");
  return {
    ...core,
    DndContext: (props: ComponentProps<typeof DndContext>) => {
      mockDrag.onDragStart = props.onDragStart;
      mockDrag.onDragOver = props.onDragOver;
      mockDrag.onDragCancel = props.onDragCancel;
      mockDrag.onDragEnd = props.onDragEnd;
      return <core.DndContext {...props} />;
    },
  };
});

const RECT = { width: 50, height: 50, top: 0, left: 0, right: 50, bottom: 50 };
const MOVE_ACROSS: DragOverEvent = {
  activatorEvent: new Event("pointerdown"),
  active: {
    id: "Orders",
    data: { current: undefined },
    rect: { current: { initial: null, translated: null } },
  },
  over: {
    id: "hidden",
    rect: RECT,
    data: { current: undefined },
    disabled: false,
  },
  collisions: null,
  delta: { x: 0, y: 0 },
};

type Columns = { visible: string[]; hidden: string[] };
const INITIAL: Columns = { visible: ["Orders"], hidden: ["Customers"] };

function setup() {
  const onChange = jest.fn<void, [Columns]>();
  const renderColumns = (value: Columns) => (
    <MultiContainerDraggableContext value={value} onChange={onChange}>
      {({ activeId, items }) => (
        <>
          <output aria-label="Visible columns">
            {items.visible.join(", ")}
          </output>
          <output aria-label="Hidden columns">{items.hidden.join(", ")}</output>
          {activeId && <output aria-label="Dragging">{activeId}</output>}
        </>
      )}
    </MultiContainerDraggableContext>
  );
  const { rerender } = render(renderColumns(INITIAL));
  const start = () => {
    act(() => mockDrag.onDragStart?.(MOVE_ACROSS));
    act(() => mockDrag.onDragOver?.(MOVE_ACROSS));
  };
  return {
    start,
    onChange,
    update: (value: Columns) => rerender(renderColumns(value)),
  };
}

it.each(["cancel", "drop outside"])(
  "restores columns after %s without saving",
  (end) => {
    const { start, onChange } = setup();
    start();
    expect(screen.getByLabelText("Hidden columns")).toHaveTextContent(
      "Customers, Orders",
    );
    expect(screen.getByLabelText("Dragging")).toHaveTextContent("Orders");
    act(() => {
      const event = { ...MOVE_ACROSS, over: null };
      if (end === "cancel") {
        mockDrag.onDragCancel?.(event);
      } else {
        mockDrag.onDragEnd?.(event);
      }
    });
    expect(screen.getByLabelText("Visible columns")).toHaveTextContent(
      "Orders",
    );
    expect(screen.getByLabelText("Hidden columns")).toHaveTextContent(
      /^Customers$/,
    );
    expect(screen.queryByLabelText("Dragging")).not.toBeInTheDocument();
    expect(onChange).not.toHaveBeenCalled();
  },
);

it("keeps the moved column visible in its new group when the parent echoes the same value", () => {
  const { start, update, onChange } = setup();
  start();
  update({ visible: ["Orders"], hidden: ["Customers"] });
  expect(screen.getByLabelText("Hidden columns")).toHaveTextContent(
    "Customers, Orders",
  );
  act(() => mockDrag.onDragEnd?.(MOVE_ACROSS));
  expect(onChange).toHaveBeenCalledWith({
    visible: [],
    hidden: ["Customers", "Orders"],
  });
  expect(screen.queryByLabelText("Dragging")).not.toBeInTheDocument();
});
