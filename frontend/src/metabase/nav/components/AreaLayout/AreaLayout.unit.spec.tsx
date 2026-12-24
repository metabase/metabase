import userEvent from "@testing-library/user-event";

import { fireEvent, renderWithProviders, screen } from "__support__/ui";

import { AreaLayout } from "./AreaLayout";

type SetupOpts = {
  title?: string;
  isNavbarOpened?: boolean;
};

const setup = ({ title, isNavbarOpened = true }: SetupOpts = {}) => {
  const onNavbarToggle = jest.fn<void, [boolean]>();

  renderWithProviders(
    <AreaLayout
      logo={<div>{"Logo"}</div>}
      title={title}
      testId="area-nav"
      headerControls={<div>{"Header controls"}</div>}
      isLoading={false}
      isNavbarOpened={isNavbarOpened}
      onNavbarToggle={onNavbarToggle}
      upperNav={null}
    >
      <div data-testid="content">{"Content"}</div>
    </AreaLayout>,
  );

  return { onNavbarToggle };
};

describe("AreaLayout", () => {
  describe("rendering", () => {
    it("renders its children", () => {
      setup();

      expect(screen.getByTestId("content")).toHaveTextContent("Content");
    });
  });

  describe("header", () => {
    it("renders the logo", () => {
      setup();

      expect(screen.getByText("Logo")).toBeInTheDocument();
    });

    it("renders the title when the navbar is open", () => {
      setup({ isNavbarOpened: true, title: "Embedding hub" });

      expect(screen.getByText("Embedding hub")).toBeInTheDocument();
    });

    it("hides the title when the navbar is closed, leaving room for the logo alone", () => {
      setup({ isNavbarOpened: false, title: "Embedding hub" });

      expect(screen.queryByText("Embedding hub")).not.toBeInTheDocument();
    });

    it("renders header controls when the navbar is open", () => {
      setup({ isNavbarOpened: true });

      expect(screen.getByText("Header controls")).toBeInTheDocument();
    });

    it("does not render header controls when the navbar is closed", () => {
      setup({ isNavbarOpened: false });

      expect(screen.queryByText("Header controls")).not.toBeInTheDocument();
    });

    it("toggles an open navbar closed", async () => {
      const { onNavbarToggle } = setup({ isNavbarOpened: true });

      await userEvent.click(
        screen.getByRole("button", { name: /close sidebar/i }),
      );

      expect(onNavbarToggle).toHaveBeenCalledWith(false);
    });

    it("toggles a closed navbar open", async () => {
      const { onNavbarToggle } = setup({ isNavbarOpened: false });

      await userEvent.click(
        screen.getByRole("button", { name: /open sidebar/i }),
      );

      expect(onNavbarToggle).toHaveBeenCalledWith(true);
    });
  });

  describe("sidebar toggle shortcuts", () => {
    it("toggles a collapsed sidebar open with '['", () => {
      const { onNavbarToggle } = setup({ isNavbarOpened: false });

      fireEvent.keyDown(document.body, { key: "[" });

      expect(onNavbarToggle).toHaveBeenCalledWith(true);
    });

    it("toggles an open sidebar closed with Cmd + '.'", () => {
      const { onNavbarToggle } = setup({ isNavbarOpened: true });

      fireEvent.keyDown(document.body, { key: ".", metaKey: true });

      expect(onNavbarToggle).toHaveBeenCalledWith(false);
    });

    it("toggles with Ctrl + '.' as well", () => {
      const { onNavbarToggle } = setup({ isNavbarOpened: false });

      fireEvent.keyDown(document.body, { key: ".", ctrlKey: true });

      expect(onNavbarToggle).toHaveBeenCalledWith(true);
    });

    it("does not toggle on '.' without a modifier", () => {
      const { onNavbarToggle } = setup({ isNavbarOpened: true });

      fireEvent.keyDown(document.body, { key: "." });

      expect(onNavbarToggle).not.toHaveBeenCalled();
    });
  });
});
