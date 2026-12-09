import type { ComponentProps } from "react";

import { mockSettings } from "__support__/settings";
import { ReduxProvider } from "__support__/storybook";

import { DataTestNowSection } from "./DataTestNowSection";

type DataTestNowSectionProps = ComponentProps<typeof DataTestNowSection>;

const args: DataTestNowSectionProps = {
  description:
    'The query reads this as the current time, so relative dates, such as "last 30 days", count from it. SQL written in this test reads the real current time.',
  now: "2026-10-13T07:30:00Z",
};

const Template = (args: DataTestNowSectionProps) => (
  <ReduxProvider
    storeInitialState={{
      settings: mockSettings({ "system-timezone": "Europe/Berlin" }),
    }}
  >
    <DataTestNowSection {...args} />
  </ReduxProvider>
);

export default {
  title: "Data Studio/Data testing/DataTestNowSection",
  component: DataTestNowSection,
  args,
};

export const Default = {
  render: Template,
};

export const RealCurrentTime = {
  render: Template,
  args: { now: null },
};
