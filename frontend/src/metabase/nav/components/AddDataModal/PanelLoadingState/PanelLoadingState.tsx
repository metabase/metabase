import { Center, Loader } from "metabase/ui";

export function PanelLoadingState() {
  return (
    <Center h="100%">
      <Loader data-testid="loading-indicator" />
    </Center>
  );
}
