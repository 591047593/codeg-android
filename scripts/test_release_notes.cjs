'use strict';

// Run with Node 22: node --test scripts/test_release_notes.cjs
const assert = require('node:assert/strict');
const { test } = require('node:test');
const { generateReleaseNotes, isSkippableCommit } = require('./gen_release_notes.cjs');

test('classifies updates, fixes, and other changes while filtering skip-ci and record commits', () => {
  const notes = generateReleaseNotes([
    { subject: '[skip ci] Record 1.1.202 and remaining dsh-go borrowings', body: '' },
    { subject: 'Add per-app language, system font scale, and server latency display', body: '' },
    { subject: 'Fix Kotlin if-expression syntax in DisplayFeature', body: '' },
    { subject: 'Restore touch access to hover-only actions and sync theme colors', body: '' },
    { subject: 'Specify shell reliability integration regressions', body: '' },
    { subject: 'ci: rename browser regression step', body: '' },
  ]);

  assert.equal(
    notes,
    [
      '### 更新内容',
      '- Add per-app language, system font scale, and server latency display',
      '',
      '### 修复内容',
      '- Fix Kotlin if-expression syntax in DisplayFeature',
      '- Restore touch access to hover-only actions and sync theme colors',
      '',
      '### 其他变更',
      '- Specify shell reliability integration regressions',
      '- rename browser regression step',
      '',
    ].join('\n'),
  );
});

test('prefers explicit structured sections from commit body when provided', () => {
  const notes = generateReleaseNotes([
    {
      subject: 'Update release notes pipeline',
      body: [
        'Summary paragraph ignored unless inside section.',
        '',
        '### 更新内容',
        '- 自动按「更新内容 / 修复内容 / 其他变更」整理发版日志',
        '',
        '### 修复内容',
        '- 过滤 [skip ci] 与发版记录提交，避免污染更新弹窗',
      ].join('\n'),
    },
  ]);

  assert.equal(
    notes,
    [
      '### 更新内容',
      '- 自动按「更新内容 / 修复内容 / 其他变更」整理发版日志',
      '',
      '### 修复内容',
      '- 过滤 [skip ci] 与发版记录提交，避免污染更新弹窗',
      '',
    ].join('\n'),
  );
});

test('handles conventional scopes, deduplication, and empty/fallback commit lists', () => {
  const scoped = generateReleaseNotes([
    { subject: 'feat(mobile): add native switcher bridge', body: '' },
    { subject: 'feat(mobile): add native switcher bridge', body: '' },
    { subject: 'fix(display): prevent double keyboard padding', body: '' },
  ]);
  assert.equal(
    scoped,
    [
      '### 更新内容',
      '- mobile: add native switcher bridge',
      '',
      '### 修复内容',
      '- display: prevent double keyboard padding',
      '',
    ].join('\n'),
  );

  const onlySkipped = generateReleaseNotes([
    { subject: '[skip ci] Record 1.1.206 release status', body: '' },
  ]);
  assert.ok(onlySkipped.includes('Record 1.1.206 release status'));
  assert.equal(isSkippableCommit('[skip ci] Record 1.1.206 release status'), true);

  assert.equal(generateReleaseNotes([]), '### 更新内容\n- 常规构建与维护更新\n');
});
