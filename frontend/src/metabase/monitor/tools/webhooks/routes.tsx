import { Route } from "metabase/router";

const webhooksPage = () =>
  import(/* webpackChunkName: "monitor-webhooks" */ "./WebhooksPage").then(
    ({ WebhooksPage }) => ({ Component: WebhooksPage }),
  );

export const getRoutes = () => (
  <>
    <Route index lazy={webhooksPage} />
    <Route path=":webhookId" lazy={webhooksPage} />
  </>
);
