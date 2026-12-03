import userEvent from "@testing-library/user-event";
import { StrictMode } from "react";

import { screen } from "__support__/ui";
import { renderWithSDKProviders } from "embedding-sdk-bundle/test/__support__/ui";
import { createMockSdkConfig } from "embedding-sdk-bundle/test/mocks/config";
import { setupSdkState } from "embedding-sdk-bundle/test/server-mocks/sdk-init";

import { SdkInternalNavigationProvider } from "./SdkInternalNavigationProvider";
import { useSdkInternalNavigation } from "./context";

function NavigationControls({ onPop }: { onPop: () => void }) {
  const { push, pop, canGoBack } = useSdkInternalNavigation();

  return (
    <>
      <button
        onClick={() => {
          push({ type: "question", id: 1, name: "Question" });
          push({ type: "question-drill", virtual: true, name: "Drill", onPop });
        }}
      >
        Open drill
      </button>
      {canGoBack && <button onClick={pop}>Back to question</button>}
    </>
  );
}

describe("SdkInternalNavigationProvider", () => {
  it("runs a popped entry's callback only once in Strict Mode", async () => {
    const onPop = jest.fn<void, []>();
    const { state } = setupSdkState({});
    renderWithSDKProviders(
      <StrictMode>
        <SdkInternalNavigationProvider>
          <NavigationControls onPop={onPop} />
        </SdkInternalNavigationProvider>
      </StrictMode>,
      {
        componentProviderProps: { authConfig: createMockSdkConfig() },
        storeInitialState: state,
      },
    );

    await userEvent.click(
      await screen.findByRole("button", { name: "Open drill" }),
    );
    await userEvent.click(
      screen.getByRole("button", { name: "Back to question" }),
    );
    expect(
      screen.queryByRole("button", { name: "Back to question" }),
    ).not.toBeInTheDocument();
    expect(onPop).toHaveBeenCalledTimes(1);
  });
});
