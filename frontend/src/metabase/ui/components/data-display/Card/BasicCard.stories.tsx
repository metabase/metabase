import { action } from "@storybook/addon-actions";

import { BasicCard, type BasicCardProps, Box, Stack, Text } from "metabase/ui";

const args: BasicCardProps = {
  title: "Ethereal Swirl Gradient",
  children:
    "Smooth, flowing gradients blending rich reds and blues in an abstract swirl.",
  primaryAction: { children: "Explore more", onClick: action("primary") },
  secondaryAction: { children: "Download now", onClick: action("secondary") },
};

const Template = (props: BasicCardProps) => (
  <Box maw="32rem">
    <BasicCard {...props} />
  </Box>
);

export default {
  title: "Components/Data display/BasicCard",
  component: BasicCard,
  args,
};

export const Default = {
  render: Template,
};

export const WithDescription = {
  render: Template,
  name: "With description",
  args: {
    title: "Metabase CLI",
    description: "Redirects to an app on your device",
    children: "Full access to Metabase as your user account.",
    primaryAction: undefined,
    secondaryAction: { children: "Revoke access", onClick: action("revoke") },
  },
};

export const WithMeta = {
  render: Template,
  name: "With top-right meta",
  args: {
    title: "Metabase CLI",
    meta: "Connected Dec 18, 2026",
    children: "Full access to Metabase as your user account.",
    primaryAction: undefined,
    secondaryAction: { children: "Revoke access", onClick: action("revoke") },
  },
};

export const Everything = {
  render: Template,
  args: {
    description: "Helper text under the title",
    meta: "2 hours ago",
    children: (
      <>
        <Text>
          Smooth, flowing gradients blending rich reds and blues in an abstract
          swirl.
        </Text>
        <Text>A second paragraph sits a small gap below the first.</Text>
      </>
    ),
  },
};

export const NoActions = {
  render: Template,
  name: "No actions",
  args: {
    primaryAction: undefined,
    secondaryAction: undefined,
  },
};

export const Stacked = {
  render: () => (
    <Stack maw="32rem">
      <BasicCard title="Title only" />
      <BasicCard
        title="Title and body"
        meta="Yesterday"
        primaryAction={{ children: "Open" }}
      >
        One paragraph of body text.
      </BasicCard>
    </Stack>
  ),
};
