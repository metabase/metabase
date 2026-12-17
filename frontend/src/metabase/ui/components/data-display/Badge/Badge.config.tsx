import { Badge } from "@mantine/core";

import type { ColorName } from "metabase/ui/colors/types";
import { color } from "metabase/ui/utils/colors";

import BadgeStyles from "./Badge.module.css";
import {
  BADGE_CATEGORY_COLORS,
  BADGE_SIZES,
  type BadgeCategoryColor,
  type BadgeSize,
} from "./constants";

const BADGE_COLORS = [
  "neutral",
  "brand",
  "negative",
  "warning",
  "positive",
] as const;

type BadgeColor = (typeof BADGE_COLORS)[number];

const FILLED_BG: Record<BadgeColor, ColorName> = {
  neutral: "feedback-neutral-strong",
  brand: "core-brand",
  negative: "feedback-negative",
  warning: "feedback-warning-strong",
  positive: "feedback-positive",
};

// The base shades above are too bright behind the dark text the dark theme
// uses, so the dark theme keeps the strong shades.
const FILLED_BG_DARK: Record<BadgeColor, ColorName> = {
  neutral: "feedback-neutral-strong",
  brand: "background_surface-brand-strong",
  negative: "feedback-negative-strong",
  warning: "feedback-warning-strong",
  positive: "feedback-positive-strong",
};

const FILLED_TEXT: Record<BadgeColor, ColorName> = {
  neutral: "core-white_constant",
  brand: "text-primary-inverse",
  negative: "text-primary-inverse",
  warning: "text-primary-inverse",
  positive: "text-primary-inverse",
};

const ACCENT_TEXT: Record<BadgeColor, ColorName> = {
  neutral: "text-primary",
  brand: "text-brand-strong",
  negative: "feedback-negative-strong",
  warning: "feedback-warning-strong",
  positive: "feedback-positive-strong",
};

// The tint is mixed from the text color over transparent, so it follows the
// text hue and stays between text and surface in both themes.
const tint = (colorName: ColorName, percent: number) =>
  `color-mix(in srgb, ${color(colorName)} ${percent}%, transparent)`;

const LIGHT_BG_PERCENT: Record<BadgeColor, number> = {
  neutral: 8,
  brand: 13,
  negative: 13,
  warning: 13,
  positive: 13,
};

const INDICATOR_BG: Record<BadgeColor, ColorName> = {
  neutral: "icon-disabled",
  brand: "core-brand",
  negative: "feedback-negative",
  warning: "feedback-warning",
  positive: "feedback-positive",
};

const SIZES = {
  xs: { height: "0.875rem", paddingX: "0.375rem", fz: "0.625rem" }, // 14px / 6px / 10px
  sm: { height: "1rem", paddingX: "0.5rem", fz: "0.6875rem" }, // 16px / 8px / 11px
  md: { height: "1.125rem", paddingX: "0.5625rem", fz: "0.75rem" }, // 18px / 9px / 12px
  lg: { height: "1.5rem", paddingX: "0.625rem", fz: "0.8125rem" }, // 24px / 10px / 13px
} as const satisfies Record<
  BadgeSize,
  { height: string; paddingX: string; fz: string }
>;

const isBadgeSize = (value: unknown): value is BadgeSize =>
  BADGE_SIZES.some((size) => size === value);

const CATEGORY_LIGHT_BG_PERCENT = 22;

// The darker accents read better with white text; the pastel ones need dark
// text. The accents look the same in both themes, so this holds in both.
const CATEGORY_FILLED_WHITE_TEXT: Record<BadgeCategoryColor, boolean> = {
  accent0: true,
  accent2: true,
  accent4: false,
  accent5: false,
  accent6: false,
  accent7: true,
};

const isBadgeCategoryColor = (value: unknown): value is BadgeCategoryColor =>
  BADGE_CATEGORY_COLORS.some((categoryColor) => categoryColor === value);

const isBadgeColor = (value: unknown): value is BadgeColor => {
  return BADGE_COLORS.some((color) => color === value);
};

type BadgeRootVars = Partial<
  Record<
    | "--badge-height"
    | "--badge-padding-x"
    | "--badge-fz"
    | "--badge-bg"
    | "--badge-color"
    | "--badge-bd"
    | "--badge-filled-bg-light"
    | "--badge-filled-bg-dark",
    string
  >
>;

export const badgeOverrides = {
  Badge: Badge.extend({
    classNames: {
      root: BadgeStyles.root,
      section: BadgeStyles.section,
    },
    vars: (_theme, props) => {
      const { size, variant, color: badgeColor } = props;
      const isIndicator = "data-indicator" in props;
      const { height, paddingX, fz } = SIZES[isBadgeSize(size) ? size : "sm"];
      const root: BadgeRootVars = {
        "--badge-height": height,
        "--badge-padding-x": paddingX,
        "--badge-fz": fz,
      };

      // Non-BadgeColor values fall through to Mantine's default resolver so
      // colors like "core-filter" can still work.
      if (isBadgeColor(badgeColor)) {
        if (isIndicator) {
          root["--badge-bg"] = color(INDICATOR_BG[badgeColor]);
        } else if (variant === "filled") {
          // Badge.module.css picks one of these per color scheme.
          Object.assign(root, {
            "--badge-filled-bg-light": color(FILLED_BG[badgeColor]),
            "--badge-filled-bg-dark": color(FILLED_BG_DARK[badgeColor]),
            "--badge-bg": "var(--badge-filled-bg)",
            "--badge-color": color(FILLED_TEXT[badgeColor]),
          } satisfies BadgeRootVars);
        } else if (variant === "light") {
          const text = ACCENT_TEXT[badgeColor];
          root["--badge-bg"] = tint(text, LIGHT_BG_PERCENT[badgeColor]);
          root["--badge-color"] = color(text);
          root["--badge-bd"] = "none";
        } else if (variant === "outline") {
          root["--badge-bg"] = "transparent";
          root["--badge-color"] = color(ACCENT_TEXT[badgeColor]);
          root["--badge-bd"] = `1px solid ${color(ACCENT_TEXT[badgeColor])}`;
        }
      } else if (isBadgeCategoryColor(badgeColor)) {
        // Chart accents are pastel, so text is the accent pulled toward the
        // primary text color to stay readable in both themes.
        const text = `color-mix(in srgb, ${color(badgeColor)} 55%, ${color("text-primary")})`;
        if (isIndicator) {
          root["--badge-bg"] = color(badgeColor);
        } else if (variant === "filled") {
          root["--badge-bg"] = color(badgeColor);
          root["--badge-color"] = CATEGORY_FILLED_WHITE_TEXT[badgeColor]
            ? color("core-white_constant")
            : `color-mix(in srgb, ${color(badgeColor)} 25%, black)`;
        } else if (variant === "light") {
          root["--badge-bg"] = tint(badgeColor, CATEGORY_LIGHT_BG_PERCENT);
          root["--badge-color"] = text;
          root["--badge-bd"] = "none";
        } else if (variant === "outline") {
          root["--badge-bg"] = "transparent";
          root["--badge-color"] = text;
          root["--badge-bd"] = `1px solid ${text}`;
        }
      }

      return { root };
    },
  }),
};
