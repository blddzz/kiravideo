import { readFileSync, readdirSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'

const output = fileURLToPath(new URL('../target/perf/results/', import.meta.url))
const metric = (text, name) => {
  const lines = text.split('\n').filter(line => line.startsWith(name + '{') || line.startsWith(name + ' '))
  return lines.reduce((sum, line) => sum + Number(line.trim().split(/\s+/).at(-1)), 0)
}
const rows = []
for (const file of readdirSync(output).filter(name => name.endsWith('.json') && name !== 'results-summary.json')) {
  const label = file.slice(0, -5)
  // A cancelled run can leave a partial set of snapshots.
  if (!readdirSync(output).includes(label + '-mysql-after.txt')) continue
  const data = JSON.parse(readFileSync(join(output, file), 'utf8'))
  const metrics = data.metrics
  const resources = readFileSync(join(output, label + '-resources.jsonl'), 'utf8')
    .split('\n').flatMap(line => {
      const value = line.match(/\{.*\}/)
      return value ? [JSON.parse(value[0])] : []
    })
  const averageCpu = service => {
    const samples = resources.filter(row => row.Name === 'kiravideo-perf-' + service + '-1')
      .map(row => Number(row.CPUPerc.replace('%', '')))
    return samples.length ? samples.reduce((sum, value) => sum + value, 0) / samples.length : null
  }
  const before = readFileSync(join(output, label + '-before.prom'), 'utf8')
  const after = readFileSync(join(output, label + '-after.prom'), 'utf8')
  const delta = name => metric(after, name) - metric(before, name)
  const acquired = delta('hikaricp_connections_acquire_seconds_count')
  const requests = metrics.http_reqs.values.count
  const mysqlBefore = readFileSync(join(output, label + '-mysql-before.txt'), 'utf8')
  const mysqlAfter = readFileSync(join(output, label + '-mysql-after.txt'), 'utf8')
  const questions = value => Number(value.match(/Questions\s+(\d+)/)[1])
  rows.push({
    label,
    requests,
    rps: metrics.http_reqs.values.rate,
    p95: metrics.http_req_duration.values['p(95)'],
    p99: metrics.http_req_duration.values['p(99)'],
    errorRate: metrics.http_req_failed.values.rate,
    contentErrorRate: metrics.content_failed.values.rate,
    dropped: metrics.dropped_iterations?.values.count || 0,
    apiCpuPercent: averageCpu('api'),
    mysqlCpuPercent: averageCpu('mysql'),
    redisCpuPercent: averageCpu('redis'),
    dbAcquireMeanMs: acquired ? delta('hikaricp_connections_acquire_seconds_sum') * 1000 / acquired : 0,
    dbStatementsPerRequest: (questions(mysqlAfter) - questions(mysqlBefore)) / requests,
    passed: Object.values(metrics).every(value => Object.values(value.thresholds || {}).every(threshold => threshold.ok)),
    endpoints: Object.fromEntries(Object.entries(metrics).filter(([name]) => name.startsWith('http_req_duration{'))
      .map(([name, value]) => [name, value.values['p(95)']])),
  })
}
rows.sort((a, b) => a.label.localeCompare(b.label, undefined, { numeric: true }))
writeFileSync(join(output, 'results-summary.json'), JSON.stringify(rows, null, 2))
console.table(rows.map(row => ({
  run: row.label, rps: Math.round(row.rps), p95ms: Math.round(row.p95),
  p99ms: Math.round(row.p99), errors: row.errorRate, dropped: row.dropped,
  apiCpu: Math.round(row.apiCpuPercent), dbWaitMs: row.dbAcquireMeanMs.toFixed(2),
  sqlPerRequest: row.dbStatementsPerRequest.toFixed(2), pass: row.passed,
})))
