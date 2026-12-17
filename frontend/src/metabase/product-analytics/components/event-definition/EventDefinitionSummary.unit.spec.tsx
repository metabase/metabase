import { render, screen } from "__support__/ui";

import { EventDefinitionSummary } from "./EventDefinitionSummary";

type SetupOpts = {
  name?: string | null;
  isDragging?: boolean;
  isOver?: boolean;
};

const setup = ({
  name = "Big orders",
  isDragging = false,
  isOver = false,
}: SetupOpts = {}) => {
  render(
    <EventDefinitionSummary
      name={name}
      placeholder="Any event"
      drop={
        isDragging ? { isOver, label: "Drop to add a condition" } : undefined
      }
      onEdit={jest.fn<void, []>()}
    />,
  );
};

describe("EventDefinitionSummary", () => {
  it("shows the event's name", () => {
    setup();

    expect(screen.getByText("Big orders")).toBeInTheDocument();
  });

  it("shows the placeholder without an event", () => {
    setup({ name: null });

    expect(screen.getByText("Any event")).toBeInTheDocument();
  });

  it("keeps showing the event's name while a segment is dragged elsewhere", () => {
    setup({ isDragging: true });

    expect(screen.getByText("Big orders")).toBeInTheDocument();
    expect(
      screen.queryByText("Drop to add a condition"),
    ).not.toBeInTheDocument();
  });

  it("says what a drop does while a segment is over it", () => {
    setup({ isDragging: true, isOver: true });

    expect(screen.getByText("Drop to add a condition")).toBeInTheDocument();
    expect(screen.queryByText("Big orders")).not.toBeInTheDocument();
  });
});
