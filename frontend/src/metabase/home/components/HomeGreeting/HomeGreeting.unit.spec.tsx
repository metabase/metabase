import { createMockSettingsState, createMockState } from "__support__/state";
import { fireEvent, renderWithProviders, screen } from "__support__/ui";
import type { User } from "metabase-types/api";
import { createMockUser } from "metabase-types/api/mocks";

import { HomeGreeting, MetabotGreeting } from "./HomeGreeting";

interface SetupOpts {
  currentUser?: User;
  showLogo?: boolean;
}

const setup = ({ currentUser, showLogo }: SetupOpts) => {
  const state = createMockState({
    currentUser,
    settings: createMockSettingsState({
      "show-metabot": showLogo,
    }),
  });

  renderWithProviders(<HomeGreeting />, { storeInitialState: state });
};

describe("HomeGreeting", () => {
  it("cancels the greeting animation timers on navigation", () => {
    jest.useFakeTimers();
    try {
      const { unmount } = renderWithProviders(<MetabotGreeting />);
      const beforeSequence = jest.getTimerCount();
      for (const key of [
        "ArrowUp",
        "ArrowUp",
        "ArrowDown",
        "ArrowDown",
        "ArrowLeft",
        "ArrowRight",
        "ArrowLeft",
        "ArrowRight",
        "b",
        "a",
      ]) {
        fireEvent.keyDown(window, { key });
      }
      expect(jest.getTimerCount()).toBeGreaterThan(beforeSequence);

      unmount();
      expect(jest.getTimerCount()).toBeLessThanOrEqual(beforeSequence);
    } finally {
      jest.useRealTimers();
    }
  });

  it("should render with logo", () => {
    setup({
      currentUser: createMockUser({ first_name: "John" }),
      showLogo: true,
    });

    expect(screen.getByText(/John/)).toBeInTheDocument();
    expect(screen.getAllByRole("img", { name: "Metabot" })).toHaveLength(2);
  });

  it("should render nothing when the welcome message is turned off", () => {
    setup({
      currentUser: createMockUser({ first_name: "John" }),
      showLogo: false,
    });

    expect(screen.queryByText(/John/)).not.toBeInTheDocument();
    expect(screen.queryByRole("img")).not.toBeInTheDocument();
  });
});
