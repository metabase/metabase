import type { ReactNode } from "react";

import { Text, Title } from "metabase/ui";

type GuideSectionProps = {
  title: string;
  children: ReactNode;
};

export const GuideSection = ({ title, children }: GuideSectionProps) => (
  <>
    <Title order={2} fz="xl" mt="lg">
      {title}
    </Title>
    {children}
  </>
);

type GuideStepProps = {
  step: number;
  title: string;
  children: ReactNode;
};

export const GuideStep = ({ step, title, children }: GuideStepProps) => (
  <>
    <Title order={3} fz="md" mt="sm">
      {step}. {title}
    </Title>
    {children}
  </>
);

export const GuideParagraph = ({ children }: { children: ReactNode }) => (
  <Text c="text-primary" lh="1.5rem">
    {children}
  </Text>
);
