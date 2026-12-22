import {
  fireEvent,
  mockGetBoundingClientRect,
  render,
  screen,
  waitFor,
} from "__support__/ui";

import {
  SegmentDragProvider,
  useSegmentDraggable,
  useSegmentDropTarget,
} from "./segment-drag";
import type { SegmentItem } from "./segments";
import { dragTo } from "./test-utils";

const ITEM: SegmentItem = { type: "segment", segmentId: 7 };

const Draggable = () => {
  const { setNodeRef, listeners } = useSegmentDraggable(ITEM);
  return (
    <div ref={setNodeRef} {...listeners}>
      Segment
    </div>
  );
};

type TargetProps = {
  onDrop: (item: SegmentItem) => void;
};

const Target = ({ onDrop }: TargetProps) => {
  const { setNodeRef, isDragging, isOver } = useSegmentDropTarget({ onDrop });
  return (
    <section ref={setNodeRef} aria-label="Target">
      {isOver ? "Over" : isDragging ? "Dragging" : "Idle"}
    </section>
  );
};

const setup = () => {
  const onDrop = jest.fn<void, [SegmentItem]>();
  const renderPage = (hasDraggable: boolean) => (
    <SegmentDragProvider>
      {hasDraggable && <Draggable />}
      <Target onDrop={onDrop} />
    </SegmentDragProvider>
  );
  const { rerender } = render(renderPage(true));
  return { onDrop, unmountDraggable: () => rerender(renderPage(false)) };
};

const expectTarget = (text: string) =>
  waitFor(() => expect(screen.getByRole("region")).toHaveTextContent(text));

describe("SegmentDragProvider", () => {
  beforeEach(() => {
    mockGetBoundingClientRect({ right: 200, bottom: 200 });
  });

  afterEach(() => {
    jest.restoreAllMocks();
  });

  it("gives the target under the pointer the dropped item", async () => {
    const { onDrop } = setup();
    await expectTarget("Idle");

    dragTo(screen.getByText("Segment"), 50, 50);
    await expectTarget("Over");
    expect(onDrop).not.toHaveBeenCalled();
    fireEvent.mouseUp(document);

    await expectTarget("Idle");
    expect(onDrop).toHaveBeenCalledTimes(1);
    expect(onDrop).toHaveBeenCalledWith(ITEM);
  });

  it("drops nothing outside the target", async () => {
    const { onDrop } = setup();

    dragTo(screen.getByText("Segment"), 500, 500);
    await expectTarget("Dragging");
    fireEvent.mouseUp(document);

    await expectTarget("Idle");
    expect(onDrop).not.toHaveBeenCalled();
  });

  it("still drops an item that unmounts during the drag", async () => {
    const { onDrop, unmountDraggable } = setup();
    dragTo(screen.getByText("Segment"), 500, 500);
    await expectTarget("Dragging");

    unmountDraggable();
    fireEvent.mouseMove(document, { clientX: 50, clientY: 50 });
    await expectTarget("Over");
    fireEvent.mouseUp(document);

    await expectTarget("Idle");
    expect(onDrop).toHaveBeenCalledTimes(1);
    expect(onDrop).toHaveBeenCalledWith(ITEM);
  });
});
