import type { ComponentProps } from "react";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";

/** A section of an action's page: a region named by its label, on the page without a card. */
export function FormSection(
  props: Omit<ComponentProps<typeof TitleSection>, "withCard" | "asRegion">,
) {
  return <TitleSection {...props} withCard={false} asRegion />;
}
