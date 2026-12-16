import { MantineProvider } from "@mantine/core";
import { render, screen } from "@testing-library/react";

import { Badge, type BadgeProps } from "./Badge";
import { badgeOverrides } from "./Badge.config";

function setup(props: BadgeProps = {}) {
  render(
    <MantineProvider theme={{ components: badgeOverrides }}>
      <Badge {...props}>Badge</Badge>
    </MantineProvider>,
  );
}

function getBadgeVar(name: string) {
  return screen
    .getByText("Badge")
    .closest(".mantine-Badge-root")
    ?.getAttribute("style")
    ?.match(new RegExp(`${name}:\\s*([^;]+)`))?.[1]
    .trim();
}

describe("Badge", () => {
  it.each([
    ["xs", "0.875rem"],
    ["sm", "1rem"],
    ["md", "1.125rem"],
    ["lg", "1.5rem"],
  ] as const)("gives size %s a height of %s", (size, height) => {
    setup({ size });
    expect(getBadgeVar("--badge-height")).toBe(height);
  });

  it("uses the sm height by default", () => {
    setup();
    expect(getBadgeVar("--badge-height")).toBe("1rem");
  });

  it("renders a light badge with a tinted background and no border by default", () => {
    setup({ color: "brand" });
    expect(getBadgeVar("--badge-bg")).toContain("color-mix");
    expect(getBadgeVar("--badge-bg")).toContain("--mb-color-text-brand-strong");
    expect(getBadgeVar("--badge-bd")).toBe("none");
  });

  it("gives an outline badge a border in its text color", () => {
    setup({ color: "negative", variant: "outline" });
    expect(getBadgeVar("--badge-color")).toBe(
      "var(--mb-color-feedback-negative-strong)",
    );
    expect(getBadgeVar("--badge-bd")).toBe(
      "1px solid var(--mb-color-feedback-negative-strong)",
    );
  });

  it("gives a filled badge a background for each color scheme", () => {
    setup({ color: "brand", variant: "filled" });
    expect(getBadgeVar("--badge-filled-bg-light")).toBe(
      "var(--mb-color-core-brand)",
    );
    expect(getBadgeVar("--badge-filled-bg-dark")).toBe(
      "var(--mb-color-background_surface-brand-strong)",
    );
  });

  it.each([
    ["accent0", true],
    ["accent7", true],
    ["accent4", false],
    ["accent6", false],
  ] as const)(
    "gives a filled %s category badge white text: %s",
    (color, isWhite) => {
      setup({ color, variant: "filled" });
      expect(
        getBadgeVar("--badge-color") === "var(--mb-color-core-white_constant)",
      ).toBe(isWhite);
    },
  );

  it("tints a light category badge with its accent color", () => {
    setup({ color: "accent2", variant: "light" });
    expect(getBadgeVar("--badge-bg")).toContain("--mb-color-accent2");
    expect(getBadgeVar("--badge-color")).toContain("--mb-color-accent2");
  });

  it("leaves other colors to Mantine", () => {
    setup({ color: "core-filter" });
    expect(getBadgeVar("--badge-bg")).not.toContain("--mb-color-");
  });
});
