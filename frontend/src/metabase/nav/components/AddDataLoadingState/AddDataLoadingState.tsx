import { Center, Loader } from "metabase/ui";

export function AddDataLoadingState() {
  return (
    <Center h="100%">
      <Loader data-testid="loading-indicator" />
    </Center>
  );
}
