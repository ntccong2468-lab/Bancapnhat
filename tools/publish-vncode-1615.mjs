import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {createHash} from 'node:crypto';
import {mkdtemp, readdir, readFile, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {setTimeout as delay} from 'node:timers/promises';
import {readRegularAsset} from './release-asset-file.mjs';
import {requiredAssets, validateCompleteRelease} from './baseline-release.mjs';
import {validateBuild, validateNativeSmoke, validateSideBySideSmoke, validateUpgradeSmoke} from './publish-vncode-windows.mjs';
import {resolveReleaseVersion} from './release-version.mjs';

const repo = 'ntccong2468-lab/Bancapnhat';
const version = '1.6.15';
const tag = `v${version}`;
const source = '7ee54618331879db738e32cc168c173814ce9a1a';
const runId = 48602906867;
const attempt = 1;
const workflowId = 392732536;
const baseline = {
  version: '1.6.14', tag: 'v1.6.14', id: 454767077,
  source: '33d178f4f85ca110ccacd098ca2c0f41531bbcdc',
  sha256: 'eb4b97819eb294971355c7515c4dd921c51a047a73072c3c477cfa3cdc213a0a',
  bytes: 149813760,
};
const baseExe = `VN-code-${baseline.version}-Windows-x64.exe`;
const baseUrl = `https://github.com/${repo}/releases/download/${baseline.tag}/${baseExe}`;
const exe = `VN-code-${version}-Windows-x64.exe`;
const msi = `VN-code-${version}-Windows-x64.msi`;
const assets = [...requiredAssets(version), 'asset-manifest.json', 'SHA256SUMS', 'gs1-smoke.json',
  'side-by-side-smoke.json', 'previous-baseline.json'];
const artifactName = `VN-code-${version}-complete-baseline`;

const gh = args => execFileSync('gh', args, {encoding: 'utf8', maxBuffer: 32 * 1024 * 1024}).trim();
const api = endpoint => JSON.parse(gh(['api', `repos/${repo}/${endpoint}`]));
const readRun = () => api(`actions/runs/${runId}`);

function requirePinnedRun(run) {
  assert.equal(run.id, runId);
  assert.equal(run.run_attempt, attempt);
  assert.equal(run.head_sha, source);
  assert.equal(run.repository.full_name, repo);
  assert.equal(run.head_repository.full_name, repo);
  assert.equal(run.workflow_id, workflowId);
  assert.equal(run.path, '.github/workflows/publish-vncode-baseline.yml');
}

async function waitForWindows() {
  const deadline = Date.now() + 250 * 60 * 1000;
  while (Date.now() < deadline) {
    const run = readRun();
    requirePinnedRun(run);
    if (run.status === 'completed') {
      validateBuild(run, source, workflowId);
      return;
    }
    console.log(`Windows run ${runId}: ${run.status}`);
    await delay(60_000);
  }
  throw new Error('Timed out waiting for the pinned Windows build');
}

function requireCompletedRun() {
  const run = readRun();
  requirePinnedRun(run);
  validateBuild(run, source, workflowId);
}

function readArtifact() {
  const matches = api(`actions/runs/${runId}/artifacts`).artifacts.filter(a => a.name === artifactName);
  assert.equal(matches.length, 1);
  const artifact = matches[0];
  assert.equal(artifact.expired, false);
  assert.equal(artifact.workflow_run.id, runId);
  assert.equal(artifact.workflow_run.head_sha, source);
  assert.match(artifact.digest, /^sha256:[a-f0-9]{64}$/);
  return {id: artifact.id, digest: artifact.digest};
}

function requireBaseline() {
  const latest = api('releases/latest');
  assert.equal(latest.id, baseline.id, 'Latest changed while preparing 1.6.15');
  assert.equal(latest.tag_name, baseline.tag);
  assert.equal(latest.target_commitish, baseline.source);
  assert.equal(latest.immutable, true);
  assert.equal(latest.draft, false);
  assert.equal(latest.prerelease, false);
  assert.equal(api(`git/ref/tags/${baseline.tag}`).object.sha, baseline.source);
  const installers = latest.assets.filter(asset => asset.name === baseExe);
  assert.equal(installers.length, 1);
  assert.equal(installers[0].digest, `sha256:${baseline.sha256}`);
  assert.equal(installers[0].size, baseline.bytes);
}

async function reviewArtifacts(dir) {
  assert.deepEqual((await readdir(dir)).sort(), [...assets].sort());
  const read = async name => JSON.parse((await readRegularAsset(join(dir, name))).toString('utf8').replace(/^\uFEFF/, ''));
  const info = await read('build-info.json');
  const manifest = await read('asset-manifest.json');
  assert.equal(info.version, version);
  assert.equal(info.sourceCommit, source);
  assert.equal(info.runId, runId);
  assert.equal(info.runAttempt, attempt);
  assert.equal(info.workflow, 'publish-vncode-baseline.yml');
  assert.equal(manifest.sourceCommit, source);
  assert.equal(manifest.version, version);
  for (const key of ['fullJavaSuiteRun', 'nativeSmokeRun', 'baselineUpgradeRun']) {
    assert.equal(info.verification[key], true, key);
  }
  const java = info.verification.java;
  assert.ok(Number.isSafeInteger(java.tests) && java.tests >= 5358, 'Full Windows suite missing');
  assert.equal(java.failures, 0);
  assert.equal(java.errors, 0);
  assert.ok(Number.isSafeInteger(java.skipped) && java.skipped >= 0 && java.skipped <= 2);
  assert.equal(java.passed, java.tests - java.skipped);
  validateNativeSmoke(await read('native-smoke.json'), version);
  validateSideBySideSmoke(await read('side-by-side-smoke.json'), version);
  const gs1 = await read('gs1-smoke.json');
  assert.equal(gs1.version, version);
  assert.equal(gs1.result, 'passed');
  assert.equal(gs1.liveGS1Mutations, false);
  const upgrade = await read('upgrade-baseline-smoke.json');
  validateUpgradeSmoke(upgrade, version, baseline.version);
  assert.equal(upgrade.fromSchema, 7);
  assert.equal(upgrade.toSchema, 7);
  assert.equal(upgrade.schemaMigration, '7 to 7');
  assert.equal(upgrade.passiveExeHandoffVerified, true);
  assert.equal(upgrade.baselineInstallerSha256, baseline.sha256);
  assert.equal(upgrade.baselineInstallerBytes, baseline.bytes);
  assert.equal(upgrade.baselineTag, baseline.tag);
  const previous = await read('previous-baseline.json');
  assert.deepEqual(previous, {version: baseline.version, tag: baseline.tag, url: baseUrl,
    sha256: baseline.sha256, bytes: baseline.bytes, skipUpgrade: false});

  const local = {};
  for (const name of assets) {
    const bytes = await readRegularAsset(join(dir, name));
    local[name] = {bytes: bytes.length, sha256: createHash('sha256').update(bytes).digest('hex')};
    assert.ok(bytes.length > 0);
  }
  for (const name of requiredAssets(version)) assert.deepEqual(manifest.files[name], local[name], name);
  assert.deepEqual(info.installer, {name: exe, ...local[exe]});
  assert.equal(upgrade.passiveExeInstallerSha256, local[exe].sha256);
  assert.equal(upgrade.passiveExeEmbeddedMsiSha256, local[msi].sha256);
  const checksums = [...requiredAssets(version), 'asset-manifest.json']
    .map(name => `${local[name].sha256}  ${name}`).sort();
  assert.deepEqual((await readFile(join(dir, 'SHA256SUMS'), 'utf8')).trim().split(/\r?\n/).sort(), checksums);
  assert.equal((await readFile(join(dir, `VN-code-${version}-Windows-x64.sha256`), 'utf8')).trim(),
    `${local[exe].sha256}  ${exe}`);
  const releaseNotes = (await readFile(join(dir, 'release-notes.md'), 'utf8')).replace(/\r\n/g, '\n');
  assert.equal(releaseNotes, await readFile(`docs/releases/VN-code-${version}.md`, 'utf8'));
  execFileSync('git', ['bundle', 'verify', join(dir, `VN-code-${version}-history.bundle`)], {stdio: 'pipe'});
  return {info, manifest, local};
}

function checkTagIfPresent() {
  const ref = `refs/tags/${tag}`;
  const existing = api(`git/matching-refs/tags/${tag}`).find(row => row.ref === ref);
  if (existing) assert.deepEqual({type: existing.object.type, sha: existing.object.sha}, {type: 'commit', sha: source});
}

function findRelease() {
  const matches = [];
  for (let page = 1; ; page++) {
    const releases = api(`releases?per_page=100&page=${page}`);
    matches.push(...releases.filter(release => release.tag_name === tag));
    if (releases.length < 100) break;
  }
  assert.ok(matches.length <= 1, 'Duplicate candidate release');
  const release = matches[0];
  if (release) {
    assert.equal(release.target_commitish, source);
    assert.equal(release.prerelease, false);
  }
  return release;
}

function verifyUploaded(release, local, complete) {
  const names = release.assets.map(asset => asset.name);
  assert.equal(names.length, new Set(names).size);
  if (complete) assert.deepEqual([...names].sort(), [...assets].sort());
  for (const asset of release.assets) {
    assert.ok(Object.hasOwn(local, asset.name), 'Unexpected release asset');
    assert.equal(asset.state, 'uploaded');
    assert.equal(asset.size, local[asset.name].bytes);
    assert.equal(asset.digest, `sha256:${local[asset.name].sha256}`);
  }
}

async function main() {
  assert.equal(process.argv[2], String(runId));
  assert.equal(process.argv[3], source);
  assert.equal((await resolveReleaseVersion({refType: 'tag', refName: tag})).version, version);
  execFileSync('git', ['diff', '--exit-code', source, 'HEAD', '--', 'pom.xml', 'src', 'build.bat', 'build.sh',
    `docs/releases/VN-code-${version}.md`, '.github/workflows/publish-vncode-baseline.yml']);
  await waitForWindows();
  const artifact = readArtifact();
  const dir = await mkdtemp(join(tmpdir(), 'vncode-1615-baseline-'));
  gh(['run', 'download', String(runId), '--repo', repo, '--name', artifactName, '--dir', dir]);
  assert.deepEqual(readArtifact(), artifact);
  const {info, manifest, local} = await reviewArtifacts(dir);
  requireCompletedRun();
  checkTagIfPresent();

  let release = findRelease();
  if (!release) {
    requireBaseline();
    gh(['release', 'create', tag, '--repo', repo, '--target', source, '--draft', '--title', `VN Code ${version}`,
      '--notes-file', join(dir, 'release-notes.md')]);
    release = findRelease();
    assert.ok(release?.draft, 'Expected one verified draft');
  }
  if (release.draft) {
    verifyUploaded(release, local, false);
    requireBaseline();
    for (const name of assets.filter(name => !release.assets.some(asset => asset.name === name))) {
      gh(['release', 'upload', tag, join(dir, name), '--repo', repo]);
    }
    const draft = api(`releases/${release.id}`);
    assert.equal(draft.draft, true);
    verifyUploaded(draft, local, true);
    requireCompletedRun();
    assert.deepEqual(readArtifact(), artifact);
    requireBaseline();
    checkTagIfPresent();
    gh(['release', 'edit', tag, '--repo', repo, '--draft=false', '--latest']);
  }

  const latest = api('releases/latest');
  assert.equal(latest.id, release.id);
  assert.equal(latest.immutable, true);
  assert.equal(api(`git/ref/tags/${tag}`).object.sha, source);
  verifyUploaded(latest, local, true);
  validateCompleteRelease(latest, manifest, source);
  const publicDir = join(dir, 'public-check');
  execFileSync(process.execPath, ['tools/baseline-release.mjs', 'verify-public', publicDir, source], {stdio: 'inherit'});
  await writeFile('publication-1.6.15.json', JSON.stringify({version, sourceCommit: source,
    releaseId: latest.id, url: latest.html_url, publishedAt: latest.published_at, buildRun: runId,
    buildAttempt: attempt, artifact, java: info.verification.java, assets: local,
    publicVerification: JSON.parse(await readFile(join(publicDir, 'public-verification.json'), 'utf8'))}, null, 2) + '\n');
}

main().catch(error => {
  console.error(error.message);
  process.exitCode = 1;
});
