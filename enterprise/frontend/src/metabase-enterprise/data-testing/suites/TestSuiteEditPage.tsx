import { KeyboardSensor, PointerSensor, useSensor } from "@dnd-kit/core";
import { useDisclosure } from "@mantine/hooks";
import { useMemo, useState } from "react";
import { msgid, ngettext, t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { Sortable, SortableList } from "metabase/common/components/Sortable";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  PaneHeader,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import { useMetadataToasts } from "metabase/common/hooks";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useNavigate, useParams } from "metabase/router";
import {
  ActionIcon,
  Button,
  Card,
  Checkbox,
  FixedSizeIcon,
  Group,
  Icon,
  Modal,
  ScrollArea,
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
import { SuiteTestSubject } from "./components";
import { useRouteTestSuite } from "./use-route-test-suite";
import {
  type SuiteCatalogTest,
  type SuiteTestCatalog,
  getSuiteTestKey,
  useSuiteTestCatalog,
} from "./use-suite-test-catalog";
import {
  getSuiteSaveErrorMessage,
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
      name: member.name,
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
  const [draft, setDraft] = useState(() => getInitialDraft(suite));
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

  const header = (
    <EditorHeader
      title={suite === undefined ? t`New suite` : t`Edit ${suite.name}`}
      canSave={draft.name.trim().length > 0 && !isSaving}
      onSave={() => save(draft)}
      onCancel={handleCancel}
    />
  );

  const details = (
    <Stack gap="md">
      <TextInput
        label={t`Name`}
        placeholder={t`Nightly revenue checks`}
        value={draft.name}
        onChange={(event) => {
          const name = event.target.value;
          setDraft((current) => ({ ...current, name }));
        }}
      />
      <Textarea
        label={t`Description`}
        placeholder={t`What this suite checks`}
        autosize
        minRows={2}
        value={draft.description}
        onChange={(event) => {
          const description = event.target.value;
          setDraft((current) => ({ ...current, description }));
        }}
      />
    </Stack>
  );

  return (
    <Stack gap="lg" maw={880}>
      {header}
      <Card withBorder p="lg">
        {details}
      </Card>
      <MemberListWithPicker
        members={draft.members}
        catalog={catalog}
        onChange={setMembers}
      />
    </Stack>
  );
}

function EditorHeader({
  title,
  canSave,
  onSave,
  onCancel,
}: {
  title: string;
  canSave: boolean;
  onSave: () => void;
  onCancel: () => void;
}) {
  const actions = (
    <Group gap="sm" wrap="nowrap">
      <Button onClick={onCancel}>{t`Cancel`}</Button>
      <Button variant="filled" disabled={!canSave} onClick={onSave}>
        {t`Save`}
      </Button>
    </Group>
  );

  return (
    <PaneHeader
      breadcrumbs={
        <DataStudioBreadcrumbs>
          <Link to={Urls.dataStudioTestSuites()}>{t`Test suites`}</Link>
          {title}
        </DataStudioBreadcrumbs>
      }
      title={<PanelHeaderTitle>{title}</PanelHeaderTitle>}
      icon="test_tube"
      actions={actions}
    />
  );
}

function SortableMembers({
  members,
  catalog,
  onChange,
  emptyLabel,
}: {
  members: DraftMember[];
  catalog: SuiteTestCatalog;
  onChange: (members: DraftMember[]) => void;
  emptyLabel: string;
}) {
  const pointerSensor = useSensor(PointerSensor, {
    activationConstraint: { distance: 5 },
  });
  const keyboardSensor = useSensor(KeyboardSensor);

  if (members.length === 0) {
    return (
      <Text c="text-secondary" ta="center" py="xl">
        {emptyLabel}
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
      gap="md"
      px="sm"
      py="sm"
      wrap="nowrap"
      bg="background_page-primary"
      className={S.memberRow}
    >
      <FixedSizeIcon name="grabber" c="text-secondary" />
      <Text c="text-secondary" w={20}>
        {index + 1}
      </Text>
      <Stack gap={2} flex={1} miw={0}>
        <Text fw="bold" truncate>
          {member.name ?? getUnavailableTestName(member.status)}
        </Text>
        {catalogTest !== undefined ? (
          <SuiteTestSubject catalogTest={catalogTest} />
        ) : (
          <Text fz="sm" c="text-secondary">
            {getTestTypeLabel(member.test_type)}
          </Text>
        )}
      </Stack>
      <ActionIcon
        variant="subtle"
        aria-label={t`Remove`}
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

function MemberListWithPicker({
  members,
  catalog,
  onChange,
}: {
  members: DraftMember[];
  catalog: SuiteTestCatalog;
  onChange: (members: DraftMember[]) => void;
}) {
  const [isPickerOpened, { open: openPicker, close: closePicker }] =
    useDisclosure(false);

  return (
    <Stack gap="sm">
      <Group justify="space-between">
        <Stack gap={0}>
          <Text fw="bold" fz="lg">{t`Tests`}</Text>
          <Text c="text-secondary" fz="sm">
            {t`They run in this order. Drag to reorder.`}
          </Text>
        </Stack>
        <Button leftSection={<Icon name="add" />} onClick={openPicker}>
          {t`Add tests`}
        </Button>
      </Group>
      <Card withBorder p={0}>
        <SortableMembers
          members={members}
          catalog={catalog}
          onChange={onChange}
          emptyLabel={t`No tests yet.`}
        />
      </Card>
      {isPickerOpened && (
        <TestPickerModal
          members={members}
          catalog={catalog}
          onAdd={(added) => {
            onChange([...members, ...added]);
            closePicker();
          }}
          onClose={closePicker}
        />
      )}
    </Stack>
  );
}

function TestPickerModal({
  members,
  catalog,
  onAdd,
  onClose,
}: {
  members: DraftMember[];
  catalog: SuiteTestCatalog;
  onAdd: (members: DraftMember[]) => void;
  onClose: () => void;
}) {
  const [searchQuery, setSearchQuery] = useState("");
  const [selectedKeys, setSelectedKeys] = useState<Set<string>>(new Set());
  const memberKeys = useMemo(
    () => new Set(members.map((member) => member.key)),
    [members],
  );
  const visibleTests = catalog.tests.filter((catalogTest) =>
    matchesSearch(catalogTest, searchQuery),
  );

  const toggle = (key: string) =>
    setSelectedKeys((current) => {
      const next = new Set(current);
      if (next.has(key)) {
        next.delete(key);
      } else {
        next.add(key);
      }
      return next;
    });

  const handleAdd = () =>
    onAdd(
      catalog.tests
        .map(toDraftMember)
        .filter((member) => selectedKeys.has(member.key)),
    );

  return (
    <Modal opened size="lg" title={t`Add tests`} onClose={onClose}>
      <Stack gap="md">
        <TextInput
          aria-label={t`Search tests`}
          placeholder={t`Search tests…`}
          leftSection={<Icon name="search" />}
          value={searchQuery}
          onChange={(event) => setSearchQuery(event.target.value)}
          autoFocus
        />
        <ScrollArea.Autosize mah={420}>
          <Stack gap="lg">
            {DATA_TEST_TYPES.map((testType) => (
              <TestTypeOptions
                key={testType}
                testType={testType}
                tests={visibleTests.filter(
                  (catalogTest) => catalogTest.testType === testType,
                )}
                memberKeys={memberKeys}
                selectedKeys={selectedKeys}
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
        </ScrollArea.Autosize>
        <Group justify="flex-end">
          <Button onClick={onClose}>{t`Cancel`}</Button>
          <Button
            variant="filled"
            disabled={selectedKeys.size === 0}
            onClick={handleAdd}
          >
            {selectedKeys.size === 0
              ? t`Add tests`
              : ngettext(
                  msgid`Add ${selectedKeys.size} test`,
                  `Add ${selectedKeys.size} tests`,
                  selectedKeys.size,
                )}
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}

function TestTypeOptions({
  testType,
  tests,
  memberKeys,
  selectedKeys,
  onToggle,
}: {
  testType: DataTestType;
  tests: SuiteCatalogTest[];
  memberKeys: Set<string>;
  selectedKeys: Set<string>;
  onToggle: (key: string) => void;
}) {
  const definition = getDataTestTypeDefinition(testType);
  if (tests.length === 0) {
    return null;
  }
  return (
    <Stack gap="xs">
      <Group gap="xs">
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
        const isMember = memberKeys.has(key);
        return (
          <Checkbox
            key={key}
            disabled={isMember}
            checked={isMember || selectedKeys.has(key)}
            onChange={() => onToggle(key)}
            label={
              <Group gap="sm" wrap="nowrap">
                <Text>{catalogTest.test.name}</Text>
                <SuiteTestSubject catalogTest={catalogTest} />
              </Group>
            }
            description={isMember ? t`Already in this suite` : undefined}
          />
        );
      })}
    </Stack>
  );
}
