import { jt, t } from "ttag";

import { useGetDatabaseQuery } from "metabase/api";
import { Link } from "metabase/common/components/Link";
import { useHasTokenFeature } from "metabase/common/hooks";
import { getUserIsAdmin } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { Anchor } from "metabase/ui";
import * as Urls from "metabase/urls";
import type {
  DataTestDatabaseRefusal,
  DataTestType,
  DatabaseId,
} from "metabase-types/api";

function isWritableConnectionRefusal(
  testType: DataTestType,
  refusal: DataTestDatabaseRefusal,
) {
  return refusal.error_code === `${testType}-test.shared-write-login`;
}

function WritableConnectionLink({ databaseId }: { databaseId: DatabaseId }) {
  const { data: database } = useGetDatabaseQuery({ id: databaseId });
  const link = (
    <Anchor
      key="link"
      component={Link}
      to={Urls.editDatabaseWritableConnection(databaseId)}
    >
      {t`Set up a writable connection`}
    </Anchor>
  );

  return database ? <>{jt`${link} for ${database.name}.`}</> : <>{link}.</>;
}

type DatabaseRefusalProps = {
  testType: DataTestType;
  databaseRefusal: DataTestDatabaseRefusal | null;
};

export function DatabaseRefusal({
  testType,
  databaseRefusal,
}: DatabaseRefusalProps) {
  const isAdmin = useSelector(getUserIsAdmin);
  const hasWritableConnection = useHasTokenFeature("writable_connection");
  if (!databaseRefusal) {
    return null;
  }

  return (
    <span data-testid="data-test-database-refusal">
      {databaseRefusal.message}
      {isAdmin &&
        hasWritableConnection &&
        isWritableConnectionRefusal(testType, databaseRefusal) && (
          <>
            {" "}
            <WritableConnectionLink databaseId={databaseRefusal.database_id} />
          </>
        )}
    </span>
  );
}
