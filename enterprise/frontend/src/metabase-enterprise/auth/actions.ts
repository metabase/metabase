import { createAsyncThunk } from "@reduxjs/toolkit";

import type { State } from "metabase/redux/store";
import { getSsoRedirectUrl } from "metabase/route-guards";
import { getSetting } from "metabase/settings";
import { redirect } from "metabase/utils/dom";

import { getSSOUrl } from "./utils";

interface ThunkConfig {
  state: State;
}

export const LOGIN_SSO = "metabase-enterprise/auth/LOGIN_SSO";
export const loginSSO = createAsyncThunk<void, string | undefined, ThunkConfig>(
  LOGIN_SSO,
  (redirectUrl: string | undefined, { getState }) => {
    const siteUrl = getSetting(getState(), "site-url");
    const ssoUrl = getSSOUrl(siteUrl, getSsoRedirectUrl(redirectUrl));

    redirect(ssoUrl);
  },
);
