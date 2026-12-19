import { Card } from "@mantine/core";

import CardStyles from "./Card.module.css";

export const cardOverrides = {
  Card: Card.extend({
    defaultProps: {
      // Mantine's default is `padding: "md"`, which is 12px in the new scale.
      // Pin the padding to "lg" (16px) to preserve the previous default.
      padding: "lg",
      shadow: "xs",
    },
    classNames: {
      root: CardStyles.root,
      section: CardStyles.section,
    },
    // Mantine sets --card-padding inline from `padding`, so a class can't override it
    vars: (theme, { variant }) => ({
      root:
        variant === "outlined" ? { "--card-padding": theme.spacing.xl } : {},
    }),
  }),
};
