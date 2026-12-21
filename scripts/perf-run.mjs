import { spawn } from 'node:child_process'
import { mkdirSync, writeFileSync, openSync, closeSync, readFileSync, existsSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = fileURLToPath(new URL('../', import.meta.url))
const output = join(root, 'target/perf/results')
process.loadEnvFile(join(root, 'target/perf/perf.env'))
const compose = ['compose', '--env-file', join(root, 'target/perf/perf.env'), '-p', 'kiravideo-perf',
  '-f', join(root, 'compose.perf.yaml')]
const [label, mode = 'mixed', vus = '10', duration = '30s', rate = '0', thinkMs = '0'] = process.argv.slice(2)
if (!label || !/^[a-zA-Z0-9_-]+$/.test(label)) {
  throw new Error('Usage: node scripts/perf-run.mjs LABEL [mixed|catalog|detail|search|search-miss|playback] [VUS] [DURATION] [RPS] [THINK_MS]')
}
if (!['mixed', 'catalog', 'detail', 'search', 'search-miss', 'playback'].includes(mode)
    || !/^\d+$/.test(vus) || Number(vus) < 1 || !/^\d+$/.test(rate)) {
  throw new Error('Choose a supported workload, a positive VU count and a nonnegative RPS value')
}
mkdirSync(output, { recursive: true })
if (existsSync(join(output, label + '.json'))) throw new Error('Choose a new label to preserve existing measurements')
const startedAt = new Date().toISOString()
const runConfig = { label, mode, vus: Number(vus), duration, rate: Number(rate), thinkMs: Number(thinkMs),
  preAllocatedVUs: Number(process.env.PERF_PREALLOCATED_VUS || 100), startedAt }
writeFileSync(join(output, label + '-config.txt'), JSON.stringify(runConfig, null, 2))

function command(args, file) {
  return new Promise((resolve, reject) => {
    const fd = file ? openSync(join(output, file), 'w') : undefined
    const child = spawn('docker', args, { cwd: root, windowsHide: true,
      stdio: fd === undefined ? 'inherit' : ['ignore', fd, fd] })
    if (fd !== undefined) closeSync(fd)
    child.once('error', reject)
    child.once('exit', code => resolve(code))
  })
}

async function metrics(suffix) {
  const port = process.env.PERF_API_PORT || '48080'
  const response = await fetch(`http://127.0.0.1:${port}/actuator/prometheus`, { signal: AbortSignal.timeout(10000) })
  if (!response.ok) throw new Error('API metrics unavailable')
  writeFileSync(join(output, label + '-' + suffix + '.prom'), await response.text())
}

await metrics('before')
await command([...compose, 'exec', '-T', '-e', 'MYSQL_PWD=perf-local-only', 'mysql', 'mysql', '-u', 'perf',
  '-N', '-e', "SHOW GLOBAL STATUS WHERE Variable_name IN ('Questions','Threads_running','Slow_queries','Bytes_sent')"],
label + '-mysql-before.txt')
const statFile = openSync(join(output, label + '-resources.jsonl'), 'w')
const containers = ['api', 'mysql', 'redis'].map(name => 'kiravideo-perf-' + name + '-1')
const stats = spawn('docker', ['stats', '--format', '{{json .}}', ...containers], {
  cwd: root, windowsHide: true, stdio: ['ignore', statFile, statFile],
})
closeSync(statFile)
let code
try {
  code = await command([...compose, 'run', '--rm', '--no-deps', '-e', 'LOAD_RUN=' + label, '-e', 'LOAD_MODE=' + mode,
    '-e', 'LOAD_VUS=' + vus, '-e', 'LOAD_DURATION=' + duration, '-e', 'LOAD_RATE=' + rate,
    '-e', 'LOAD_THINK_MS=' + thinkMs, 'k6'], label + '.log')
} finally {
  stats.kill()
}
await metrics('after')
await command([...compose, 'exec', '-T', '-e', 'MYSQL_PWD=perf-local-only', 'mysql', 'mysql', '-u', 'perf',
  '-N', '-e', "SHOW GLOBAL STATUS WHERE Variable_name IN ('Questions','Threads_running','Slow_queries','Bytes_sent')"],
label + '-mysql-after.txt')
const summary = JSON.parse(readFileSync(join(output, label + '.json'), 'utf8'))
writeFileSync(join(output, label + '-config.txt'), JSON.stringify({ ...runConfig,
  finishedAt: new Date().toISOString(), exitCode: code }, null, 2))
console.log(JSON.stringify({ label, exitCode: code,
  rps: summary.metrics.http_reqs.values.rate,
  p95: summary.metrics.http_req_duration.values['p(95)'],
  p99: summary.metrics.http_req_duration.values['p(99)'],
  errors: summary.metrics.http_req_failed.values.rate,
  dropped: summary.metrics.dropped_iterations?.values.count || 0,
}))
process.exitCode = code
