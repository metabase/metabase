import { action } from "@storybook/addon-actions";
import type { ComponentProps } from "react";

import { ReduxProvider } from "__support__/storybook";
import { ExternalLink } from "metabase/common/components/ExternalLink";
import { Box } from "metabase/ui";

import { UpsellBannerInner } from "./UpsellBanner";
import S from "./Upsells.module.css";

const args = {
  children: "Discover the power of Metabase Enterprise.",
  upsellAction: {
    kind: "externalLink",
    url: "https://www.metabase.com",
  } as const,
  buttonText: "Try for free",
  campaign: "upsell-banner",
  location: "storybook",
  title: "Upgrade now",
  large: false,
};

const argTypes = {
  children: {
    control: { type: "text" },
  },
  buttonText: {
    control: { type: "text" },
  },
  campaign: {
    control: { type: "text" },
  },
  location: {
    control: { type: "text" },
  },
  title: {
    control: { type: "text" },
  },
  large: {
    control: { type: "boolean" },
  },
};

type UpsellBannerProps = ComponentProps<typeof UpsellBannerInner>;

const DefaultTemplate = (args: UpsellBannerProps) => (
  <ReduxProvider>
    <Box>
      <UpsellBannerInner {...args} />
    </Box>
  </ReduxProvider>
);

const SecondaryTemplate = ({ children, ...args }: UpsellBannerProps) => (
  <ReduxProvider>
    <Box>
      <UpsellBannerInner {...args}>
        {children}
        <ExternalLink
          className={S.SecondaryCTALink}
          href="https://www.metabase.com/docs/latest/"
        >
          Learn more
        </ExternalLink>
      </UpsellBannerInner>
    </Box>
  </ReduxProvider>
);

export default {
  title: "Patterns/Upsells/Banner",
  component: UpsellBannerInner,
  args,
  argTypes,
};

export const Default = {
  render: DefaultTemplate,
};

export const Secondary = {
  render: SecondaryTemplate,
};

export const WithInternalLink = {
  render: DefaultTemplate,
  args: {
    ...args,
    upsellAction: { kind: "internalLink", to: "/internal-link" },
    buttonText: "Internal link text",
  },
};

export const WithOnClick = {
  render: (args: UpsellBannerProps) => (
    <ReduxProvider>
      <Box>
        <UpsellBannerInner
          {...args}
          upsellAction={{ kind: "callback", onClick: action("clicked") }}
        />
      </Box>
    </ReduxProvider>
  ),
};

export const Dismissible = {
  render: (args: UpsellBannerProps) => (
    <ReduxProvider>
      <Box>
        <UpsellBannerInner {...args} dismissible />
      </Box>
    </ReduxProvider>
  ),
  args: {
    ...args,
    onDismiss: action("dismiss"),
  },
};

export const Large = {
  render: DefaultTemplate,
  args: { ...args, large: true },
};
