import { useState } from "react";

import { ReduxProvider } from "__support__/storybook";
import upsellPerformanceToolsImage from "assets/img/upsell-performance-tools.png";
import { ExternalLink } from "metabase/common/components/ExternalLink";
import { Box, Modal } from "metabase/ui";

import { UpsellBigCardInner, type UpsellBigCardProps } from "./UpsellBigCard";
import S from "./Upsells.module.css";

const args = {
  children:
    "Find and fix issues fast, with an overview of all errors and model caching logs.",
  buttonText: "Try for free",
  campaign: "upsell-big-card",
  location: "storybook",
  title: "Troubleshoot faster",
  illustrationSrc: upsellPerformanceToolsImage,
} as const;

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
};

const EXTERNAL_LINK_ACTION = {
  kind: "externalLink",
  url: "https://www.metabase.com",
} as const;

const DefaultTemplate = (args: UpsellBigCardProps) => (
  <ReduxProvider>
    <Box>
      <UpsellBigCardInner {...args} upsellAction={EXTERNAL_LINK_ACTION} />
    </Box>
  </ReduxProvider>
);

const SecondaryTemplate = ({ children, ...args }: UpsellBigCardProps) => (
  <ReduxProvider>
    <Box>
      <UpsellBigCardInner {...args} upsellAction={EXTERNAL_LINK_ACTION}>
        {children}
        <ExternalLink
          className={S.SecondaryCTALink}
          href="https://www.metabase.com/docs/latest/"
        >
          Learn more
        </ExternalLink>
      </UpsellBigCardInner>
    </Box>
  </ReduxProvider>
);

const ModalTemplate = ({ children, ...args }: UpsellBigCardProps) => {
  const [opened, setOpened] = useState(false);
  return (
    <ReduxProvider>
      <Modal
        opened={opened}
        onClose={() => setOpened(false)}
        title="Hello, Storybook"
      >
        I am just a basic Mantine modal.
      </Modal>
      <Box>
        <UpsellBigCardInner
          {...args}
          upsellAction={{ kind: "callback", onClick: () => setOpened(true) }}
        >
          {children}
          <ExternalLink
            className={S.SecondaryCTALink}
            href="https://www.metabase.com/docs/latest/"
          >
            Learn more
          </ExternalLink>
        </UpsellBigCardInner>
      </Box>
    </ReduxProvider>
  );
};

export default {
  title: "Patterns/Upsells/BigCard",
  component: UpsellBigCardInner,
  args,
  argTypes,
};

export const Default = {
  render: DefaultTemplate,
  parameters: {
    loki: { skip: true },
  },
};

export const Secondary = {
  render: SecondaryTemplate,
  parameters: {
    loki: { skip: true },
  },
};

export const ModalStory = {
  render: ModalTemplate,
  parameters: {
    loki: { skip: true },
  },
};
