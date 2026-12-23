import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";

import { type UpsellAction, UpsellCta } from "./UpsellCta";

type SetupOpts = {
  buttonText: string;
  upsellAction: UpsellAction;
};

function setup({ buttonText, upsellAction }: SetupOpts) {
  const user = userEvent.setup();
  const mockOnClickCapture = jest.fn<void, []>();

  renderWithProviders(
    <>
      <Route path="/admin/settings" element={<div>Settings</div>} />
      <Route
        path="/"
        element={
          <UpsellCta
            upsellAction={upsellAction}
            onClickCapture={mockOnClickCapture}
            buttonText={buttonText}
          />
        }
      />
    </>,
    {
      withRouter: true,
      initialRoute: "/",
    },
  );

  return {
    user,
    mockOnClickCapture,
  };
}

describe("UpsellCta", () => {
  beforeEach(() => {
    jest.clearAllMocks();
  });

  describe("callback variant", () => {
    it("should render a button that calls onClick", async () => {
      const mockOnClick = jest.fn<void, []>();

      const { mockOnClickCapture, user } = setup({
        upsellAction: { kind: "callback", onClick: mockOnClick },
        buttonText: "Click me",
      });

      const button = screen.getByRole("button", { name: "Click me" });
      await user.click(button);

      expect(mockOnClick).toHaveBeenCalledTimes(1);
      expect(mockOnClickCapture).toHaveBeenCalledTimes(1);
    });
  });

  describe("external URL variant", () => {
    it("should render an external link to the url", async () => {
      const { mockOnClickCapture, user } = setup({
        buttonText: "External link",
        upsellAction: { kind: "externalLink", url: "https://example.com" },
      });

      const link = screen.getByRole("link", { name: "External link" });
      expect(link).toBeInTheDocument();
      expect(link).toHaveAttribute("href", "https://example.com");
      await user.click(link);

      expect(mockOnClickCapture).toHaveBeenCalledTimes(1);
    });
  });

  describe("internal link variant", () => {
    it("should render an in-app link", async () => {
      const { mockOnClickCapture, user } = setup({
        buttonText: "Internal link",
        upsellAction: { kind: "internalLink", to: "/admin/settings" },
      });

      const link = screen.getByText("Internal link");
      expect(link).toBeInTheDocument();
      expect(link.tagName).toBe("A");

      await user.click(link);

      expect(mockOnClickCapture).toHaveBeenCalledTimes(1);
    });
  });
});
