import userEvent from "@testing-library/user-event";

import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import type { User } from "metabase-types/api";
import { createMockUser } from "metabase-types/api/mocks";

import type { UserProfileData } from "../../types";

import type { UserProfileFormProps } from "./UserProfileForm";
import UserProfileForm from "./UserProfileForm";

const setup = (props: UserProfileFormProps) => {
  const state = createMockState();

  renderWithProviders(<UserProfileForm {...props} />, {
    storeInitialState: state,
  });
};

describe("UserProfileForm", () => {
  it("should show a success message after form submit", async () => {
    const props = getProps({
      onSubmit: jest.fn().mockResolvedValue({}),
    });

    setup(props);

    await userEvent.clear(screen.getByLabelText("First name"));
    await userEvent.type(screen.getByLabelText("First name"), "New name");
    await userEvent.click(screen.getByText("Update"));

    expect(await screen.findByText("Success")).toBeInTheDocument();
  });

  it("should let a user who can change their email edit it", async () => {
    const onSubmit = jest.fn<void, [User, UserProfileData]>();
    const user = createMockUser({ can_change_email: true });
    setup(getProps({ user, onSubmit }));

    const emailInput = screen.getByLabelText("Email");
    await userEvent.clear(emailInput);
    await userEvent.type(emailInput, "new@metabase.test");
    await userEvent.click(screen.getByRole("button", { name: "Update" }));

    await waitFor(() =>
      expect(onSubmit).toHaveBeenCalledWith(
        user,
        expect.objectContaining({ email: "new@metabase.test" }),
      ),
    );
    expect(
      screen.queryByText("Ask an admin to change your email."),
    ).not.toBeInTheDocument();
  });

  it("should show the email read-only to a user who cannot change it, and still save the other fields", async () => {
    const onSubmit = jest.fn<void, [User, UserProfileData]>();
    const user = createMockUser({ can_change_email: false });
    setup(getProps({ user, onSubmit }));

    const emailInput = screen.getByLabelText("Email");
    expect(emailInput).toHaveAttribute("readonly");
    expect(
      screen.getByText("Ask an admin to change your email."),
    ).toBeInTheDocument();
    await userEvent.type(emailInput, "new@metabase.test");
    expect(emailInput).toHaveValue(user.email);

    const firstNameInput = screen.getByLabelText("First name");
    await userEvent.clear(firstNameInput);
    await userEvent.type(firstNameInput, "New name");
    await userEvent.click(screen.getByRole("button", { name: "Update" }));

    await waitFor(() =>
      expect(onSubmit).toHaveBeenCalledWith(
        user,
        expect.objectContaining({ first_name: "New name", email: user.email }),
      ),
    );
  });
});

const getProps = (
  opts?: Partial<UserProfileFormProps>,
): UserProfileFormProps => ({
  user: createMockUser(),
  locales: null,
  isSsoUser: false,
  onSubmit: jest.fn(),
  ...opts,
});
