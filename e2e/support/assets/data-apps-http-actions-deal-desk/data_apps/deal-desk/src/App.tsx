import {
  useAction,
  useActionInfiniteQuery,
  useActionQuery,
} from "@metabase/embedding-sdk-react/data-app";

import {
  addDealTags,
  getDeal,
  listDealActivity,
  postDealUpdate,
} from "./metabase.schema";

const DEAL_ID = 42;
// The echo endpoint answers any page, so the app ends the activity here.
const LAST_ACTIVITY_PAGE = 3;
const DEAL_UPDATE = "Deal 42 is ready for review";
const DEAL_TAGS = ["renewal", "enterprise"];

export default function App() {
  return (
    <main style={{ fontFamily: "sans-serif", padding: 24 }}>
      <h1>Deal desk</h1>
      <Deal />
      <Activity />
      <DealUpdate />
      <DealTags />
    </main>
  );
}

function Deal() {
  const { data, error } = useActionQuery(getDeal, { deal_id: DEAL_ID });

  return (
    <section>
      <h2>Deal</h2>
      {data ? (
        <>
          <output aria-label="Deal name">{data.name}</output>
          <output aria-label="Deal amount">{data.amount}</output>
        </>
      ) : null}
      {error ? <p role="alert">{error.data.message}</p> : null}
    </section>
  );
}

function Activity() {
  const { pages, hasNextPage, fetchNextPage, error } = useActionInfiniteQuery(
    listDealActivity,
    {
      params: { page: 1 },
      getNextParams: (lastPage) => {
        const page = Number(lastPage.page);
        return page < LAST_ACTIVITY_PAGE ? { page: page + 1 } : null;
      },
    },
  );

  return (
    <section>
      <h2>Activity</h2>
      <ul aria-label="Activity">
        {pages.map(({ page }) => (
          <li key={page}>Page {page}</li>
        ))}
      </ul>
      {hasNextPage ? (
        <button type="button" onClick={() => fetchNextPage()}>
          Load more
        </button>
      ) : null}
      {error ? <p role="alert">{error.data.message}</p> : null}
    </section>
  );
}

function DealUpdate() {
  const { execute, isExecuting, result, error } = useAction(postDealUpdate);

  const onPost = () =>
    // The hook keeps the failure in `error`, which the page shows.
    execute({ text: DEAL_UPDATE }).catch(() => null);

  return (
    <section>
      <h2>Slack</h2>
      <button type="button" disabled={isExecuting} onClick={onPost}>
        Post to Slack
      </button>
      {result ? <output aria-label="Slack post">Posted</output> : null}
      {error ? <p role="alert">{error.data.message}</p> : null}
    </section>
  );
}

function DealTags() {
  const { execute, isExecuting, result, error } = useAction(addDealTags);

  const onTag = () =>
    // The hook keeps the failure in `error`, which the page shows.
    execute({ tags: DEAL_TAGS }).catch(() => null);

  return (
    <section>
      <h2>Tags</h2>
      <button type="button" disabled={isExecuting} onClick={onTag}>
        Tag deal
      </button>
      {result ? (
        <>
          <output aria-label="Sent query">{result.query}</output>
          <output aria-label="Sent tags">{JSON.stringify(result.tags)}</output>
        </>
      ) : null}
      {error ? <p role="alert">{error.data.message}</p> : null}
    </section>
  );
}
