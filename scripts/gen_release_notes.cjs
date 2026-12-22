'use strict';

// Generates structured Markdown release notes (更新内容 / 修复内容 / 其他变更)
// from git commits between two refs. Used by .github/workflows/auto-release.yml.
const { execFileSync } = require('node:child_process');
const fs = require('node:fs');

const RECORD_SEP = '\x1e';
const FIELD_SEP = '\x1f';

const SKIP_SUBJECT_RE = /^(?:\[(?:skip ci|ci skip)\]\s*|merge (?:pull request|branch|remote-tracking branch)\b|record\s+\d+\.\d+\.\d+\b)/i;
const FIX_PREFIX_RE = /^(?:fix|bugfix|hotfix)(?:\(([^)]+)\))?!?:\s*/i;
const UPDATE_PREFIX_RE = /^(?:feat|perf|ui|style|enhance)(?:\(([^)]+)\))?!?:\s*/i;
const OTHER_PREFIX_RE = /^(?:chore|ci|build|docs|test|refactor|revert)(?:\(([^)]+)\))?!?:\s*/i;

const FIX_VERB_RE = /^(?:fix(?:es|ed)?|restore|prevent|avoid|resolve|repair|guard|stop|block|patch|workaround|修复|修正|解决|避免|防止|拦截)\b|^(?:修复|修正|解决|避免|防止)/i;
const OTHER_VERB_RE = /^(?:specify|cover|test|document|record|bump|clean\s?up|remove unused|rename|format|lint|refactor|补充测试|新增测试|整理文档|清理)/i;

function cleanText(text) {
  return String(text || '')
    .replace(/^[-*•]\s+/, '')
    .replace(/\s+/g, ' ')
    .trim();
}

function stripConventionalPrefix(subject, regex) {
  const match = subject.match(regex);
  if (!match) return subject.trim();
  const scope = match[1] ? match[1].trim() : '';
  const rest = subject.slice(match[0].length).trim();
  if (!rest) return subject.trim();
  return scope ? `${scope}: ${rest}` : rest;
}

function isSkippableCommit(subject) {
  const trimmed = String(subject || '').trim();
  if (!trimmed) return true;
  if (/\[(?:skip ci|ci skip)\]/i.test(trimmed)) return true;
  return SKIP_SUBJECT_RE.test(trimmed);
}

function extractStructuredBody(body) {
  const sections = { updates: [], fixes: [], other: [] };
  let current = null;
  for (const rawLine of String(body || '').split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line) continue;
    if (/^#{1,6}\s*(?:更新内容|新增功能|新功能|优化内容|features?|changes?|updates?)\s*$/i.test(line)) {
      current = 'updates';
      continue;
    }
    if (/^#{1,6}\s*(?:修复内容|问题修复|bug\s*fixes?|fixes?)\s*$/i.test(line)) {
      current = 'fixes';
      continue;
    }
    if (/^#{1,6}\s*(?:其他变更|其他|维护|chore|other|maintenance)\s*$/i.test(line)) {
      current = 'other';
      continue;
    }
    if (/^#{1,6}\s+/.test(line)) {
      current = null;
      continue;
    }
    if (current && /^[-*•]\s+/.test(line)) {
      const item = cleanText(line);
      if (item) sections[current].push(item);
    }
  }
  const total = sections.updates.length + sections.fixes.length + sections.other.length;
  return total > 0 ? sections : null;
}

function classifySubject(subject) {
  const trimmed = cleanText(subject);
  if (FIX_PREFIX_RE.test(trimmed)) {
    return { bucket: 'fixes', text: stripConventionalPrefix(trimmed, FIX_PREFIX_RE) };
  }
  if (UPDATE_PREFIX_RE.test(trimmed)) {
    return { bucket: 'updates', text: stripConventionalPrefix(trimmed, UPDATE_PREFIX_RE) };
  }
  if (OTHER_PREFIX_RE.test(trimmed)) {
    return { bucket: 'other', text: stripConventionalPrefix(trimmed, OTHER_PREFIX_RE) };
  }
  if (FIX_VERB_RE.test(trimmed)) {
    return { bucket: 'fixes', text: trimmed };
  }
  if (OTHER_VERB_RE.test(trimmed)) {
    return { bucket: 'other', text: trimmed };
  }
  return { bucket: 'updates', text: trimmed };
}

function pushUnique(list, seen, text) {
  const normalized = cleanText(text);
  if (!normalized) return;
  const key = normalized.toLowerCase();
  if (seen.has(key)) return;
  seen.add(key);
  list.push(normalized);
}

function generateReleaseNotes(commits) {
  const valid = commits.filter(c => c && cleanText(c.subject));
  const meaningful = valid.filter(c => !isSkippableCommit(c.subject));
  const active = meaningful.length > 0 ? meaningful : valid;

  const buckets = { updates: [], fixes: [], other: [] };
  const seen = { updates: new Set(), fixes: new Set(), other: new Set() };

  for (const commit of active) {
    const structured = extractStructuredBody(commit.body);
    if (structured) {
      for (const bucket of ['updates', 'fixes', 'other']) {
        for (const item of structured[bucket]) pushUnique(buckets[bucket], seen[bucket], item);
      }
      continue;
    }
    const { bucket, text } = classifySubject(commit.subject);
    pushUnique(buckets[bucket], seen[bucket], text);
  }

  const sections = [];
  if (buckets.updates.length > 0) {
    sections.push(['### 更新内容', ...buckets.updates.map(item => `- ${item}`)].join('\n'));
  }
  if (buckets.fixes.length > 0) {
    sections.push(['### 修复内容', ...buckets.fixes.map(item => `- ${item}`)].join('\n'));
  }
  if (buckets.other.length > 0) {
    sections.push(['### 其他变更', ...buckets.other.map(item => `- ${item}`)].join('\n'));
  }
  if (sections.length === 0) {
    return '### 更新内容\n- 常规构建与维护更新\n';
  }
  return sections.join('\n\n') + '\n';
}

function readGitCommits({ from = '', to = 'HEAD', cwd = process.cwd() } = {}) {
  const range = from ? `${from}..${to}` : to;
  const raw = execFileSync(
    'git',
    ['log', '--no-merges', `--format=%s${FIELD_SEP}%b${RECORD_SEP}`, range],
    { cwd, encoding: 'utf8', maxBuffer: 10 * 1024 * 1024 },
  );
  return raw
    .split(RECORD_SEP)
    .map(entry => entry.trim())
    .filter(Boolean)
    .map(entry => {
      const idx = entry.indexOf(FIELD_SEP);
      if (idx < 0) return { subject: entry.trim(), body: '' };
      return {
        subject: entry.slice(0, idx).trim(),
        body: entry.slice(idx + 1).trim(),
      };
    });
}

function parseArgs(argv) {
  const args = { from: '', to: 'HEAD', output: '' };
  for (let i = 0; i < argv.length; i++) {
    const flag = argv[i];
    if (flag === '--from' && i + 1 < argv.length) args.from = argv[++i];
    else if (flag === '--to' && i + 1 < argv.length) args.to = argv[++i];
    else if (flag === '--output' && i + 1 < argv.length) args.output = argv[++i];
  }
  return args;
}

if (require.main === module) {
  const args = parseArgs(process.argv.slice(2));
  const commits = readGitCommits({ from: args.from, to: args.to });
  const notes = generateReleaseNotes(commits);
  if (args.output) {
    fs.writeFileSync(args.output, notes, 'utf8');
  } else {
    process.stdout.write(notes);
  }
}

module.exports = {
  classifySubject,
  extractStructuredBody,
  generateReleaseNotes,
  isSkippableCommit,
  readGitCommits,
};
