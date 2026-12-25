import { Icon, Stack, Toast, type ToastVariant } from "metabase/ui";
import {
  StoryJsx,
  StoryRow,
  StorySection,
  StoryShowcase,
} from "metabase/ui/stories/showcase";

import { TOAST_VARIANTS } from "./Toast";
import S from "./Toast.module.css";

export default {
  title: "Components/Feedback/Toast",
  component: Toast,
};

const noop = () => undefined;

const COLORED_VARIANTS: { variant: ToastVariant; title: string }[] = [
  { variant: "negative", title: "Negative" },
  { variant: "warning", title: "Warning" },
];

const BUTTON_COUNTS = [0, 1, 2] as const;

const CLOSE_BUTTON_STATES = [
  { id: "default", label: "Default" },
  { id: "hover", label: "Hover" },
  { id: "pressed", label: "Pressed" },
] as const;

// The pseudo-states addon has to target the close button itself, since that's
// the element the `:hover` and `:active` rules sit on.
const closeButtonSelectorFor = (stateId: string) =>
  `[data-state-row="${stateId}"] .${S.dismiss}`;

export const Default = {
  args: {
    message: "The title goes here",
    variant: "neutral",
    leftSection: "icon",
    confirmText: "Apply",
    secondaryText: "Cancel",
    canClose: true,
  },
  argTypes: {
    message: { control: { type: "text" } },
    variant: {
      options: TOAST_VARIANTS,
      control: { type: "inline-radio" },
    },
    leftSection: {
      options: ["none", "icon"],
      mapping: {
        none: undefined,
        icon: <Icon name="model" size={16} c="tooltip-text" />,
      },
      control: { type: "inline-radio" },
    },
    confirmText: { control: { type: "text" } },
    secondaryText: { control: { type: "text" } },
    canClose: { control: { type: "boolean" } },
    onConfirm: { action: "confirmed" },
    onSecondary: { action: "secondary" },
    onDismiss: { action: "dismissed" },
  },
};

export const Overview = {
  render: () => (
    <StoryShowcase title="Toast">
      <StorySection
        title="No buttons"
        description="Message with icon and a close button."
      >
        <Stack gap="sm" align="flex-start">
          <StoryJsx>{`<Toast message="..." leftSection={<Icon name="model" size={16} />} onDismiss={...} />`}</StoryJsx>
          <Toast
            message="The title goes here"
            leftSection={<Icon name="model" size={16} c="tooltip-text" />}
            onDismiss={noop}
          />
        </Stack>
      </StorySection>

      <StorySection title="One button" description="A primary confirm action.">
        <Stack gap="sm" align="flex-start">
          <StoryJsx>{`<Toast message="..." confirmText="Button" onConfirm={...} onDismiss={...} />`}</StoryJsx>
          <Toast
            message="The title goes here"
            leftSection={<Icon name="model" size={16} c="tooltip-text" />}
            confirmText="Button"
            onConfirm={noop}
            onDismiss={noop}
          />
        </Stack>
      </StorySection>

      <StorySection
        title="Two buttons"
        description="Primary confirm plus a secondary action."
      >
        <Stack gap="sm" align="flex-start">
          <StoryJsx>{`<Toast message="..." confirmText="Apply" secondaryText="Cancel" onConfirm={...} onSecondary={...} />`}</StoryJsx>
          <Toast
            message="The title goes here"
            leftSection={<Icon name="model" size={16} c="tooltip-text" />}
            confirmText="Apply"
            secondaryText="Cancel"
            onConfirm={noop}
            onSecondary={noop}
            onDismiss={noop}
          />
        </Stack>
      </StorySection>

      <StorySection
        title="Not closable"
        description="The close button can be hidden."
      >
        <Stack gap="sm" align="flex-start">
          <StoryJsx>{`<Toast message="..." canClose={false} confirmText="Apply" secondaryText="Cancel" />`}</StoryJsx>
          <Toast
            canClose={false}
            message="You've changed 2 filters."
            confirmText="Apply"
            secondaryText="Cancel"
            onConfirm={noop}
            onSecondary={noop}
          />
        </Stack>
      </StorySection>

      <StorySection
        title="Long message"
        description="The message wraps; buttons keep their size."
      >
        <Stack gap="sm" align="flex-start">
          <Toast
            message="This is a much longer toast message that should wrap onto multiple lines to demonstrate how the toast lays out its content when the text does not fit on a single line."
            confirmText="Confirm"
            secondaryText="Cancel"
            onConfirm={noop}
            onSecondary={noop}
            onDismiss={noop}
          />
        </Stack>
      </StorySection>

      {COLORED_VARIANTS.map(({ variant, title }) => (
        <StorySection
          key={variant}
          title={title}
          description={`<Toast variant="${variant}" ... />`}
        >
          {BUTTON_COUNTS.map((buttonCount) => (
            <StoryRow
              key={buttonCount}
              label={buttonCount === 1 ? "1 button" : `${buttonCount} buttons`}
            >
              <Toast
                variant={variant}
                message="The title goes here"
                leftSection={<Icon name="model" size={16} />}
                confirmText="Button"
                secondaryText="Button"
                onConfirm={buttonCount > 0 ? noop : undefined}
                onSecondary={buttonCount > 1 ? noop : undefined}
                onDismiss={noop}
              />
            </StoryRow>
          ))}
        </StorySection>
      ))}

      <StorySection
        title="Close button"
        description="Default, hover and pressed, in each variant."
      >
        {CLOSE_BUTTON_STATES.map(({ id, label }) => (
          <StoryRow key={id} label={label}>
            {TOAST_VARIANTS.map((variant) => (
              <Toast
                key={variant}
                data-state-row={id}
                variant={variant}
                message="The title goes here"
                onDismiss={noop}
              />
            ))}
          </StoryRow>
        ))}
      </StorySection>
    </StoryShowcase>
  ),
  args: { theme: "light" },
  parameters: {
    controls: { include: ["theme"] },
    pseudo: {
      hover: [closeButtonSelectorFor("hover")],
      active: [closeButtonSelectorFor("pressed")],
    },
  },
};

export const OverviewDark = {
  ...Overview,
  args: { ...Overview.args, theme: "dark" },
};
