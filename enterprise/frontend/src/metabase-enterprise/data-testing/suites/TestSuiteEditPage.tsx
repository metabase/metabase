import { KeyboardSensor, PointerSensor, useSensor } from "@dnd-kit/core";
import { sortableKeyboardCoordinates } from "@dnd-kit/sortable";
import { useHotkeys } from "@mantine/hooks";
import { useMemo, useState } from "react";
import { msgid, ngettext, t } from "ttag";
import _ from "underscore";

import { Link } from "metabase/common/components/Link";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { Sortable, SortableList } from "metabase/common/components/Sortable";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  PaneHeader,
  PaneHeaderActions,
} from "metabase/common/data-studio/components/PaneHeader";
import { useMetadataToasts } from "metabase/common/hooks";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useNavigate, useParams } from "metabase/router";
import {
  ActionIcon,
  Box,
  Card,
  Checkbox,
  Divider,
  FixedSizeIcon,
  Flex,
  Group,
  Icon,
  Stack,
  Text,
  TextInput,
  Textarea,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import {
  useCreateTestSuiteMutation,
  useUpdateTestSuiteMutation,
} from "metabase-enterprise/api";
import {
  DATA_TEST_TYPES,
  type DataTestType,
  type TestSuite,
  type TestSuiteMemberStatus,
} from "metabase-types/api";

import {
  trackDataTestSuiteCreated,
  trackDataTestSuiteUpdated,
} from "../analytics";
import { getDataTestTypeDefinition } from "../test-types";

import S from "./TestSuiteEditPage.module.css";
import { CatalogTestSubject } from "./components";
import { useRouteTestSuite } from "./use-route-test-suite";
import {
  type SuiteCatalogTest,
  type SuiteTestCatalog,
  useSuiteTestCatalog,
} from "./use-suite-test-catalog";
import {
  getSuiteSaveErrorMessage,
  getSuiteTestKey,
  getTestTypeIcon,
  getTestTypeLabel,
  getUnavailableTestName,
} from "./utils";

type DraftMember = {
  key: string;
  test_type: string;
  test_entity_id: string;
  name: string | undefined;
  status: TestSuiteMemberStatus;
};

type SuiteDraft = {
  name: string;
  description: string;
  members: DraftMember[];
};

function getInitialDraft(suite: TestSuite | undefined): SuiteDraft {
  return {
    name: suite?.name ?? "",
    description: suite?.description ?? "",
    members: (suite?.members ?? []).map((member) => ({
      key: getSuiteTestKey(member.test_type, member.test_entity_id),
      test_type: member.test_type,
      test_entity_id: member.test_entity_id,
      name: member.status === "readable" ? member.name : undefined,
      status: member.status,
    })),
  };
}

function toDraftMember(catalogTest: SuiteCatalogTest): DraftMember {
  return {
    key: getSuiteTestKey(catalogTest.testType, catalogTest.test.entity_id),
    test_type: catalogTest.testType,
    test_entity_id: catalogTest.test.entity_id,
    name: catalogTest.test.name,
    status: "readable",
  };
}

function matchesSearch(catalogTest: SuiteCatalogTest, searchQuery: string) {
  return catalogTest.test.name
    .toLowerCase()
    .includes(searchQuery.trim().toLowerCase());
}

export function TestSuiteEditPage() {
  const { suiteId } = useParams<{ suiteId?: string }>();
  const isNew = suiteId === undefined;
  const { suite, isLoading, error } = useRouteTestSuite();
  const catalog = useSuiteTestCatalog();
  usePageTitle(isNew ? t`New suite` : t`Edit suite`);

  const isReady = (isNew || suite !== undefined) && !catalog.isLoading;
  const content = !isReady ? (
    <LoadingAndErrorWrapper
      loading={isLoading || catalog.isLoading}
      error={error ?? catalog.error}
    />
  ) : (
    <SuiteEditor suite={suite} catalog={catalog} />
  );

  return <PageContainer>{content}</PageContainer>;
}

function useSaveSuite(suite: TestSuite | undefined) {
  const [createSuite, { isLoading: isCreating }] = useCreateTestSuiteMutation();
  const [updateSuite, { isLoading: isUpdating }] = useUpdateTestSuiteMutation();
  const navigate = useNavigate();
  const { sendErrorToast, sendSuccessToast } = useMetadataToasts();

  const save = async (draft: SuiteDraft) => {
    const body = {
      name: draft.name.trim(),
      description: draft.description.trim() || null,
      members: draft.members.map(({ test_type, test_entity_id }) => ({
        test_type,
        test_entity_id,
      })),
    };
    const result =
      suite === undefined
        ? await createSuite(body)
        : await updateSuite({ id: suite.id, ...body });
    const trackSave =
      suite === undefined
        ? trackDataTestSuiteCreated
        : trackDataTestSuiteUpdated;
    if (result.data === undefined) {
      trackSave({ suiteId: suite?.id ?? null, result: "failure" });
      sendErrorToast(getSuiteSaveErrorMessage(result.error));
      return;
    }
    trackSave({ suiteId: result.data.id, result: "success" });
    sendSuccessToast(suite === undefined ? t`Suite created` : t`Suite saved`);
    navigate(Urls.dataStudioTestSuite(result.data.id));
  };

  return { save, isSaving: isCreating || isUpdating };
}

function SuiteEditor({
  suite,
  catalog,
}: {
  suite: TestSuite | undefined;
  catalog: SuiteTestCatalog;
}) {
  const [initialDraft] = useState(() => getInitialDraft(suite));
  const [draft, setDraft] = useState(initialDraft);
  const isDirty = !_.isEqual(draft, initialDraft);
  const { save, isSaving } = useSaveSuite(suite);
  const navigate = useNavigate();

  const handleCancel = () =>
    navigate(
      suite === undefined
        ? Urls.dataStudioTestSuites()
        : Urls.dataStudioTestSuite(suite.id),
    );

  const setMembers = (members: DraftMember[]) =>
    setDraft((current) => ({ ...current, members }));

  const isValid = draft.name.trim().length > 0;
  const handleSave = () => {
    if (isDirty && isValid && !isSaving) {
      save(draft);
    }
  };
  useHotkeys([["mod+s", handleSave]], []);

  return (
    <Stack gap="xl" h="100%" mih={440}>
      <PaneHeader
        breadcrumbs={
          <DataStudioBreadcrumbs>
            <Link to={Urls.dataStudioTestSuites()}>{t`Test suites`}</Link>
            {suite === undefined ? t`New suite` : t`Edit ${suite.name}`}
          </DataStudioBreadcrumbs>
        }
        title={
          <TextInput
            flex={1}
            miw={0}
            aria-label={t`Name`}
            placeholder={t`Suite name`}
            autoFocus={suite === undefined}
            variant="unstyled"
            classNames={{ input: S.name }}
            value={draft.name}
            onChange={(event) => {
              const name = event.target.value;
              setDraft((current) => ({ ...current, name }));
            }}
          />
        }
        tabs={
          <Textarea
            aria-label={t`Description`}
            placeholder={t`Add a description`}
            variant="unstyled"
            autosize
            minRows={1}
            maxRows={4}
            classNames={{ input: S.description }}
            value={draft.description}
            onChange={(event) => {
              const description = event.target.value;
              setDraft((current) => ({ ...current, description }));
            }}
          />
        }
        icon="test_tube"
        className={S.header}
        actions={
          <PaneHeaderActions
            isDirty={isDirty}
            alwaysVisible
            isValid={isValid}
            isSaving={isSaving}
            onSave={handleSave}
            onCancel={handleCancel}
          />
        }
      />
      <SuiteTests
        members={draft.members}
        catalog={catalog}
        onChange={setMembers}
      />
    </Stack>
  );
}

type SuiteTestsProps = {
  members: DraftMember[];
  catalog: SuiteTestCatalog;
  onChange: (members: DraftMember[]) => void;
};

function SuiteTests({ members, catalog, onChange }: SuiteTestsProps) {
  return (
    <Card withBorder p={0} flex={1} mih={0}>
      <Flex h="100%">
        <TestPicker members={members} catalog={catalog} onChange={onChange} />
        <Divider orientation="vertical" />
        <Stack gap={0} flex={1} miw={0}>
          <Stack gap={2} px="lg" py="md">
            <Text fw="bold" aria-live="polite">
              {ngettext(
                msgid`Run order (${members.length} test)`,
                `Run order (${members.length} tests)`,
                members.length,
              )}
            </Text>
            <Text
              fz="sm"
              c="text-secondary"
            >{t`Drag to reorder, or use Space and the arrow keys.`}</Text>
          </Stack>
          <Divider />
          <Box flex={1} style={{ overflow: "auto" }}>
            <SortableMembers
              members={members}
              catalog={catalog}
              onChange={onChange}
            />
          </Box>
        </Stack>
      </Flex>
    </Card>
  );
}

function SortableMembers({ members, catalog, onChange }: SuiteTestsProps) {
  const pointerSensor = useSensor(PointerSensor, {
    activationConstraint: { distance: 5 },
  });
  const keyboardSensor = useSensor(KeyboardSensor, {
    coordinateGetter: sortableKeyboardCoordinates,
  });

  if (members.length === 0) {
    return (
      <Text c="text-secondary" ta="center" py="xl">
        {t`Select tests to add them to this suite.`}
      </Text>
    );
  }

  return (
    <SortableList
      items={members}
      getId={(member) => member.key}
      sensors={[pointerSensor, keyboardSensor]}
      onSortEnd={({ itemIds }) =>
        onChange(
          itemIds.flatMap((itemId) =>
            members.filter((member) => member.key === itemId),
          ),
        )
      }
      renderItem={({ item, id, index }) => (
        <Sortable id={id}>
          <MemberRow
            member={item}
            index={index}
            catalogTest={catalog.getTest(item.test_type, item.test_entity_id)}
            onRemove={() =>
              onChange(members.filter((member) => member.key !== item.key))
            }
          />
        </Sortable>
      )}
    />
  );
}

function MemberRow({
  member,
  index,
  catalogTest,
  onRemove,
}: {
  member: DraftMember;
  index: number;
  catalogTest: SuiteCatalogTest | undefined;
  onRemove: () => void;
}) {
  return (
    <Group
      gap="sm"
      px="sm"
      py="xs"
      wrap="nowrap"
      bg="background_page-primary"
      className={S.memberRow}
    >
      <FixedSizeIcon name="grabber" c="text-secondary" />
      <Text c="text-secondary" miw={16}>
        {index + 1}
      </Text>
      <FixedSizeIcon name={getTestTypeIcon(member.test_type)} c="core-brand" />
      <Stack gap={2} flex={1} miw={0}>
        <Text lh="md" fw="bold" truncate title={member.name}>
          {member.name ?? getUnavailableTestName(member.status)}
        </Text>
        {catalogTest !== undefined ? (
          <Box c="text-secondary" fz="sm">
            <CatalogTestSubject catalogTest={catalogTest} />
          </Box>
        ) : (
          <Text fz="sm" c="text-secondary">
            {getTestTypeLabel(member.test_type)}
          </Text>
        )}
      </Stack>
      <ActionIcon
        variant="subtle"
        aria-label={t`Remove`}
        aria-description={member.name ?? getUnavailableTestName(member.status)}
        onClick={onRemove}
        onKeyDown={(event) => {
          if (event.key === "Enter" || event.key === " ") {
            event.stopPropagation();
          }
        }}
      >
        <Icon name="close" />
      </ActionIcon>
    </Group>
  );
}

function TestPicker({ members, catalog, onChange }: SuiteTestsProps) {
  const [searchQuery, setSearchQuery] = useState("");
  const memberKeys = useMemo(
    () => new Set(members.map((member) => member.key)),
    [members],
  );
  const visibleTests = catalog.tests.filter((catalogTest) =>
    matchesSearch(catalogTest, searchQuery),
  );

  const toggle = (test: SuiteCatalogTest) => {
    const member = toDraftMember(test);
    onChange(
      memberKeys.has(member.key)
        ? members.filter((item) => item.key !== member.key)
        : [...members, member],
    );
  };

  return (
    <Stack w="44%" gap={0} miw={0}>
      <Box p="md">
        <TextInput
          aria-label={t`Search tests`}
          placeholder={t`Search tests…`}
          leftSection={<Icon name="search" />}
          value={searchQuery}
          onChange={(event) => setSearchQuery(event.target.value)}
          onKeyDown={(event) => {
            if (event.key === "Escape") {
              setSearchQuery("");
            }
          }}
        />
      </Box>
      <Stack gap="md" pb="md" style={{ overflow: "auto" }}>
        {DATA_TEST_TYPES.map((testType) => (
          <TestTypeOptions
            key={testType}
            testType={testType}
            tests={visibleTests.filter((test) => test.testType === testType)}
            memberKeys={memberKeys}
            onToggle={toggle}
          />
        ))}
        {visibleTests.length === 0 && (
          <Text
            c="text-secondary"
            ta="center"
            py="lg"
          >{t`No tests found`}</Text>
        )}
      </Stack>
    </Stack>
  );
}

function TestTypeOptions({
  testType,
  tests,
  memberKeys,
  onToggle,
}: {
  testType: DataTestType;
  tests: SuiteCatalogTest[];
  memberKeys: Set<string>;
  onToggle: (test: SuiteCatalogTest) => void;
}) {
  const definition = getDataTestTypeDefinition(testType);
  if (tests.length === 0) {
    return null;
  }
  return (
    <Stack gap={0}>
      <Group gap="xs" px="md" mb="xs">
        <FixedSizeIcon name={definition.icon} c="text-secondary" />
        <Text fw="bold" c="text-secondary" fz="sm">
          {definition.getTypePluralLabel()}
        </Text>
      </Group>
      {tests.map((catalogTest) => {
        const key = getSuiteTestKey(
          catalogTest.testType,
          catalogTest.test.entity_id,
        );
        return (
          <Checkbox
            key={key}
            px="md"
            py="xs"
            classNames={{ root: S.option, labelWrapper: S.labelWrapper }}
            checked={memberKeys.has(key)}
            onChange={() => onToggle(catalogTest)}
            label={
              <Stack gap={2}>
                <Text lh="md" truncate title={catalogTest.test.name}>
                  {catalogTest.test.name}
                </Text>
                <Box c="text-secondary" fz="sm">
                  <CatalogTestSubject catalogTest={catalogTest} />
                </Box>
              </Stack>
            }
          />
        );
      })}
    </Stack>
  );
}
