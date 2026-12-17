import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";

import { FixInMBCodeButton } from "./FixInMBCodeButton";

describe("FixInMBCodeButton", () => {
  it("opens a single encoded draft from the keyboard without using the clipboard", async () => {
    const prompt = 'A + B & C? #1 🐛\nFix "50% &send=true#submit".';
    const clipboard = navigator.clipboard;
    try {
      Object.assign(navigator, { clipboard: undefined });
      renderWithProviders(<FixInMBCodeButton prompt={prompt} />);
      const link = screen.getByRole("link", { name: "Fix in MB Code" });
      expect(link).toHaveAccessibleDescription(
        "Open an editable draft in MB Code",
      );
      expect(link).toHaveAttribute(
        "href",
        `mbcode://chat?prompt=${encodeURIComponent(prompt)}`,
      );

      const activate = jest.fn((event: MouseEvent) => event.preventDefault());
      link.addEventListener("click", activate);
      expect(activate).not.toHaveBeenCalled();
      await userEvent.tab();
      expect(link).toHaveFocus();
      await userEvent.keyboard("{Enter}");
      expect(activate).toHaveBeenCalledTimes(1);
    } finally {
      Object.assign(navigator, { clipboard });
    }
  });

  it.each([" \n\t\u202e", "Malformed\ud800"])(
    "omits the launch action for an invalid draft %j",
    (prompt) => {
      renderWithProviders(<FixInMBCodeButton prompt={prompt} />);
      expect(screen.queryByRole("link")).not.toBeInTheDocument();
    },
  );

  it("removes control characters the receiver rejects and preserves line breaks", () => {
    renderWithProviders(
      <FixInMBCodeButton prompt={"Fix\u202e this\u0085\nTest\u0007"} />,
    );
    expect(screen.getByRole("link")).toHaveAttribute(
      "href",
      "mbcode://chat?prompt=Fix%20this%0ATest",
    );
  });

  it("omits the link when the encoded URL would exceed the receiver limit", () => {
    const prompt = "a".repeat(8192 - "mbcode://chat?prompt=".length);
    const { rerender } = renderWithProviders(
      <FixInMBCodeButton prompt={prompt} />,
    );
    expect(screen.getByRole("link")).toHaveAttribute(
      "href",
      `mbcode://chat?prompt=${prompt}`,
    );
    rerender(<FixInMBCodeButton prompt={prompt.slice(1) + "é"} />);
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });
});
