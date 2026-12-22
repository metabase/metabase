import { action } from "@storybook/addon-actions";
import type { ComponentProps } from "react";

import { ReduxProvider } from "__support__/storybook";
import { Box } from "metabase/ui";

import { UpsellPillInner } from "./UpsellPill";

const args = {
  children: "Metabase Enterprise is so great",
  upsellAction: { kind: "externalLink", url: "https://www.metabase.com" },
  campaign: "enterprise",
  location: "enterprise-page-footer",
};

const argTypes = {
  children: {
    control: { type: "text" },
  },
  campaign: {
    control: { type: "text" },
  },
  location: {
    control: { type: "text" },
  },
};

type UpsellPillProps = ComponentProps<typeof UpsellPillInner>;

const DefaultTemplate = (args: UpsellPillProps) => (
  <ReduxProvider>
    <Box>
      <UpsellPillInner {...args} />
    </Box>
  </ReduxProvider>
);

const NarrowTemplate = (args: UpsellPillProps) => (
  <ReduxProvider>
    <Box style={{ maxWidth: "10rem" }}>
      <UpsellPillInner {...args} />
    </Box>
  </ReduxProvider>
);

export default {
  title: "Patterns/Upsells/Pill",
  component: UpsellPillInner,
  args,
  argTypes,
};

export const Default = {
  render: DefaultTemplate,
};

export const WithOnClick = {
  render: DefaultTemplate,
  args: {
    ...args,
    upsellAction: { kind: "callback", onClick: action("clicked") },
  },
};

export const Multiline = {
  render: NarrowTemplate,
};
