import { AttributeCard, type AttributeCardProps, Box } from "metabase/ui";

const args: AttributeCardProps = {
  title: "Unknown location",
  meta: "11:08 PM (+00:00)",
  attributes: [
    { status: "positive", value: "Active", label: "Status" },
    { icon: "globe", value: "0:0:0:0:0:0:0:1", label: "IP address" },
    { icon: "string", value: "Chrome on macOS", label: "Browser" },
    { icon: "calendar", value: "December 18, 2026", label: "Signed in" },
  ],
};

const Template = (props: AttributeCardProps) => (
  <Box maw="36rem">
    <AttributeCard {...props} />
  </Box>
);

export default {
  title: "Components/Data display/AttributeCard",
  component: AttributeCard,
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
    meta: undefined,
    attributes: [
      { status: "warning", value: "Full access", label: "Scope" },
      { icon: "calendar", value: "December 18, 2026", label: "Connected" },
      { icon: "person", value: "Maz Ameli", label: "Authorized by" },
    ],
  },
};

export const Statuses = {
  render: Template,
  args: {
    title: "Sync status",
    meta: undefined,
    attributes: [
      { status: "positive", value: "Healthy", label: "Positive" },
      { status: "warning", value: "Degraded", label: "Warning" },
      { status: "negative", value: "Failed", label: "Negative" },
      { status: "neutral", value: "Paused", label: "Neutral" },
    ],
  },
};

export const LongValues = {
  render: Template,
  name: "Long values",
  args: {
    attributes: [
      {
        icon: "globe",
        value: "2001:0db8:85a3:0000:0000:8a2e:0370:7334",
        label: "IP address",
      },
      {
        icon: "string",
        value: "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) Chrome/131",
        label: "User agent",
      },
      { icon: "calendar", value: "December 18, 2026" },
    ],
  },
};
