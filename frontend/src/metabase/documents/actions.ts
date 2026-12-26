import { openUrl } from "metabase/redux/app";
import { NAVIGATE_TO_NEW_CARD } from "metabase/redux/dashboard";
import type { Dispatch } from "metabase/redux/store";
import { navigate } from "metabase/router";
import * as Urls from "metabase/urls";
import type { Document } from "metabase-types/api";

export const navigateBackToDocument = (documentId: number) => () => {
  navigate(Urls.document({ id: documentId }));
};

export const navigateToCardFromDocument =
  (url: string, document?: Document | null) => (dispatch: Dispatch) => {
    if (document) {
      dispatch({
        type: NAVIGATE_TO_NEW_CARD,
        payload: {
          model: "document",
          id: document.id,
          name: document.name,
        },
      });
    }

    dispatch(openUrl(url));
  };
