import { createAction } from "redux-actions";

import type { QueryBuilderState } from "metabase/redux/store";

import { SET_CURRENT_STATE } from "../store/actions";

export const setCurrentState =
  createAction<QueryBuilderState["currentState"]>(SET_CURRENT_STATE);
