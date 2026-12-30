import { fireEvent, renderWithProviders, screen } from "__support__/ui";

import { LegendCaption } from "./LegendCaption";

type SetupOpts = {
  isHrefPending?: boolean;
};

const HREF = "/question#abc";

function setup({ isHrefPending = false }: SetupOpts = {}) {
  const getHref = jest.fn(() => HREF);
  const props = {
    title: "Orders",
    getHref,
    onSelectTitle: jest.fn(),
  };
  const { rerender } = renderWithProviders(
    <LegendCaption {...props} isHrefPending={isHrefPending} />,
  );

  const setHrefPending = (isPending: boolean) =>
    rerender(<LegendCaption {...props} isHrefPending={isPending} />);

  return { getHref, setHrefPending };
}

const getTitleLink = () => screen.getByRole("link", { name: "Orders" });

describe("LegendCaption", () => {
  it("doesn't build the title's link until the title is pointed at", () => {
    const { getHref } = setup();

    expect(getHref).not.toHaveBeenCalled();
    expect(getTitleLink()).not.toHaveAttribute("href", HREF);
  });

  it("builds the title's link when the pointer enters it", () => {
    setup();

    fireEvent.mouseEnter(getTitleLink());

    expect(getTitleLink()).toHaveAttribute("href", HREF);
  });

  it("builds the title's link when the pointer moves over a title it was already resting on", () => {
    setup();

    fireEvent.mouseMove(getTitleLink());

    expect(getTitleLink()).toHaveAttribute("href", HREF);
  });

  it("builds the title's link once its card has loaded, if it was pointed at while loading", () => {
    const { setHrefPending } = setup({ isHrefPending: true });

    fireEvent.mouseEnter(getTitleLink());
    expect(getTitleLink()).not.toHaveAttribute("href", HREF);

    setHrefPending(false);

    expect(getTitleLink()).toHaveAttribute("href", HREF);
  });
});
