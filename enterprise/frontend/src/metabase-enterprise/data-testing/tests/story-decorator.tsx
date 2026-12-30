import type { ComponentType } from "react";

import { getMainStore } from "__support__/entities-store";
import { createMockState } from "__support__/state";
import { TestWrapper } from "__support__/ui";

const store = getMainStore(createMockState());

export function DataTestStoryDecorator(Story: ComponentType) {
  return (
    <TestWrapper store={store} withRouter withKBar={false} withDND={false}>
      <Story />
    </TestWrapper>
  );
}
