import { spawn, spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { closeSync, existsSync, mkdirSync, openSync, readFileSync, writeFileSync } from 'node:fs'
import { createConnection, createServer } from 'node:net'
import { join } from 'node:path'
import { setTimeout as sleep } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'

const root = fileURLToPath(new URL('../', import.meta.url))
const frontend = join(root, 'frontend')
const logDir = join(root, 'target', 'dev')
const windows = process.platform === 'win32'
const controlPath = '\\\\.\\pipe\\kiravideo-dev-' + createHash('sha256').update(root.toLowerCase()).digest('hex')
const compose = ['compose', '--progress', 'plain', '-p', 'kiravideo-dev', '-f', 'compose.yaml']
const services = ['mysql', 'rabbitmq', 'minio', 'qdrant', 'redis']
const children = new Map()
const stop = new AbortController()
const interrupted = new Error('Development apps stopped.')
const shutdownClients = new Set()
let shutdownRequested = false

function listenForShutdown() {
  const server = createServer(socket => {
    shutdownClients.add(socket)
    socket.on('error', () => {})
    socket.once('close', () => shutdownClients.delete(socket))
    shutdownRequested = true
    stop.abort(interrupted)
  })
  return new Promise((resolve, reject) => {
    server.once('error', reject)
    server.listen(controlPath, () => resolve(server))
  })
}

function requestShutdown() {
  return new Promise((resolve, reject) => {
    const socket = createConnection(controlPath)
    let response = ''
    socket.setEncoding('utf8')
    socket.on('data', chunk => { response += chunk })
    socket.once('error', reject)
    socket.once('end', () => {
      if (response === '0\n' || response === '1\n') resolve(Number(response))
      else reject(new Error('The launcher closed before confirming shutdown. Run stop-dev.cmd again.'))
    })
  })
}

function stopMiddleware() {
  const { SILICONFLOW_API_KEY: apiKey, ...env } = process.env
  const result = spawnSync('docker', [...compose, 'stop', '--timeout', '30', ...services], {
    cwd: root, env, stdio: 'inherit', windowsHide: true,
  })
  if (result.status === 0) {
    console.log('Development middleware stopped. Data volumes retained.')
    return 0
  }
  console.error('Could not stop the development middleware. Check Docker and run stop-dev.cmd again.')
  return 1
}

function start(command, args, { cwd = root, env, log } = {}) {
  stop.signal.throwIfAborted()
  const fd = log ? openSync(log, 'w') : undefined
  try {
    const child = spawn(command, args, {
      cwd, env, windowsHide: true, detached: !windows,
      stdio: fd === undefined ? 'inherit' : ['ignore', fd, fd],
    })
    const done = new Promise(resolve => {
      child.once('error', error => resolve(error.message))
      child.once('close', (code, signal) => resolve(signal ?? code))
    })
    children.set(child, done)
    done.then(() => children.delete(child))
    return done
  } finally {
    if (fd !== undefined) closeSync(fd)
  }
}

async function run(command, args, options) {
  const result = await start(command, args, options)
  if (result !== 0) throw new Error(`${command} ${args.join(' ')} failed (${result})`)
}

function launch(name, command, args, options) {
  const log = join(logDir, `${name}.log`)
  start(command, args, { ...options, log }).then(result => {
    stop.abort(new Error(`${name} exited (${result}). See ${log}`))
  })
  return log
}

async function waitFor(label, ready) {
  const deadline = Date.now() + 90_000
  while (Date.now() < deadline) {
    stop.signal.throwIfAborted()
    if (await ready()) return
    await sleep(500, undefined, { signal: stop.signal })
  }
  throw new Error(`Timed out waiting for ${label}. See ${logDir}`)
}

async function httpReady(url) {
  try {
    const response = await fetch(url, { signal: AbortSignal.timeout(1500) })
    await response.body?.cancel()
    return response.ok
  } catch {
    return false
  }
}

function checkPort(name, port) {
  return new Promise((resolve, reject) => {
    const server = createServer()
    server.once('error', error => {
      reject(new Error(`${name} cannot listen on 127.0.0.1:${port} (${error.code}). Choose another ${name}.`))
    })
    server.listen(Number(port), '127.0.0.1', () => server.close(resolve))
  })
}

function port(name, fallback) {
  const value = process.env[name] ?? String(fallback)
  if (!/^\d+$/.test(value) || Number(value) < 1 || Number(value) > 65535) {
    throw new Error(`${name} must be a port number from 1 to 65535`)
  }
  return String(Number(value))
}

async function startDevelopment(ai) {
  const envFile = join(root, '.env')
  if (existsSync(envFile)) process.loadEnvFile(envFile)
  const { SILICONFLOW_API_KEY: apiKey, ...baseEnv } = process.env
  if (ai && !apiKey?.trim()) throw new Error('Set SILICONFLOW_API_KEY in the root .env file or Windows user environment')

  const apiPort = port('DEV_API_PORT', 8080)
  const webPort = port('DEV_WEB_PORT', 5173)
  const localUrl = value => `http://127.0.0.1:${value}`
  const apiUrl = localUrl(apiPort)
  const webUrl = localUrl(webPort)
  const middlewarePorts = {
    MYSQL_PORT: port('DEV_MYSQL_PORT', 33306),
    RABBITMQ_PORT: port('DEV_RABBITMQ_PORT', 35672),
    RABBITMQ_MANAGEMENT_PORT: port('DEV_RABBITMQ_MANAGEMENT_PORT', 35673),
    MINIO_PORT: port('DEV_MINIO_PORT', 29000),
    MINIO_CONSOLE_PORT: port('DEV_MINIO_CONSOLE_PORT', 29001),
    QDRANT_HTTP_PORT: port('DEV_QDRANT_HTTP_PORT', 16333),
    QDRANT_GRPC_PORT: port('DEV_QDRANT_GRPC_PORT', 16334),
    REDIS_PORT: port('DEV_REDIS_PORT', 36379),
  }
  const ports = [apiPort, webPort, ...Object.values(middlewarePorts)]
  if (new Set(ports).size !== ports.length) {
    throw new Error('Use a different port for each development service')
  }
  const env = { ...baseEnv, ...middlewarePorts }
  const minioUrl = localUrl(env.MINIO_PORT)
  const qdrantUrl = localUrl(env.QDRANT_HTTP_PORT)
  await Promise.all([checkPort('DEV_API_PORT', apiPort), checkPort('DEV_WEB_PORT', webPort)])

  for (const [setting, binary] of [['KIRAVIDEO_MEDIA_FFMPEG', 'ffmpeg'], ['KIRAVIDEO_MEDIA_FFPROBE', 'ffprobe']]) {
    if (spawnSync(env[setting] || binary, ['-version'], { stdio: 'ignore', windowsHide: true }).status !== 0) {
      throw new Error(`Put ${binary} on PATH or set ${setting} in the root .env file`)
    }
  }
  if (spawnSync('docker', ['info', '--format', '{{.OSType}}'], { env, encoding: 'utf8', windowsHide: true }).stdout?.trim() !== 'linux') {
    throw new Error('Start Docker with the Linux container engine and retry')
  }

  console.log('Preparing development middleware…')
  await run('docker', [...compose, 'config', '--quiet'], { env })
  const minioImage = spawnSync('docker', [...compose, 'config', '--images', 'minio'], {
    cwd: root, env, encoding: 'utf8', windowsHide: true,
  }).stdout?.trim()
  if (!minioImage) throw new Error('Could not resolve the MinIO image from compose.yaml')
  if (spawnSync('docker', ['image', 'inspect', minioImage], { env, stdio: 'ignore', windowsHide: true }).status !== 0) {
    await run('docker', [...compose, 'build', 'minio'], { env })
  }
  await run('docker', [...compose, 'up', '-d', '--wait', '--wait-timeout', '120', ...services], { env })
  await Promise.all([
    waitFor('MinIO', () => httpReady(`${minioUrl}/minio/health/ready`)),
    waitFor('Qdrant', () => httpReady(`${qdrantUrl}/readyz`)),
  ])

  console.log('Building the API and Worker JAR…')
  const mavenArgs = ['-B', '-ntp', '-DskipTests', 'package']
  if (windows) await run('cmd.exe', ['/d', '/c', 'mvnw.cmd', ...mavenArgs], { env })
  else await run('./mvnw', mavenArgs, { env })

  const vite = join(frontend, 'node_modules', 'vite', 'bin', 'vite.js')
  const lockStamp = join(frontend, 'node_modules', '.kiravideo-lock-sha256')
  const lockHash = createHash('sha256').update(readFileSync(join(frontend, 'package-lock.json'))).digest('hex')
  if (!existsSync(vite) || !existsSync(lockStamp) || readFileSync(lockStamp, 'utf8') !== lockHash) {
    console.log('Installing frontend dependencies…')
    const options = { cwd: frontend, env }
    if (windows) await run('cmd.exe', ['/d', '/c', 'npm.cmd', 'ci'], options)
    else await run('npm', ['ci'], options)
    writeFileSync(lockStamp, lockHash)
  }

  mkdirSync(logDir, { recursive: true })
  const java = env.JAVA_HOME ? join(env.JAVA_HOME, 'bin', windows ? 'java.exe' : 'java') : 'java'
  const jar = join(root, 'target', 'kiravideo-0.1.0-SNAPSHOT.jar')
  const appEnv = {
    ...env,
    SPRING_DATASOURCE_URL: `jdbc:mysql://127.0.0.1:${env.MYSQL_PORT}/${env.MYSQL_DATABASE || 'kiravideo'}`,
    SPRING_RABBITMQ_HOST: '127.0.0.1',
    SPRING_RABBITMQ_PORT: env.RABBITMQ_PORT,
    MINIO_ENDPOINT: minioUrl,
    MINIO_PUBLIC_ENDPOINT: minioUrl,
    QDRANT_URL: qdrantUrl,
    REDIS_HOST: '127.0.0.1',
    VIDEO_CACHE_ENABLED: env.VIDEO_CACHE_ENABLED ?? 'true',
    VIDEO_BLOOM_ENABLED: env.VIDEO_BLOOM_ENABLED ?? 'true',
    UPLOAD_PROGRESS_ENABLED: env.UPLOAD_PROGRESS_ENABLED ?? 'true',
    QUESTION_RATE_LIMIT_ENABLED: env.QUESTION_RATE_LIMIT_ENABLED ?? 'true',
    REDIS_SESSION_ENABLED: env.REDIS_SESSION_ENABLED ?? 'true',
    ...(ai ? { SILICONFLOW_API_KEY: apiKey } : {}),
  }
  const profile = role => `--spring.profiles.active=${role}${ai ? ',siliconflow' : ''}`
  launch('api', java, ['-jar', jar, profile('api'), `--server.port=${apiPort}`, '--server.address=127.0.0.1',
    '--server.servlet.session.cookie.name=KIRAVIDEO_DEV_SESSION'], { env: appEnv })
  await waitFor('API', () => httpReady(`${apiUrl}/actuator/health`))
  const workerLog = launch('worker', java, ['-jar', jar, profile('worker')], { env: appEnv })
  launch('frontend', process.execPath, [vite, '--host', '127.0.0.1', '--port', webPort, '--strictPort'], {
    cwd: frontend, env: { ...baseEnv, KIRAVIDEO_API_URL: apiUrl },
  })
  await Promise.all([
    waitFor('Worker', () => readFileSync(workerLog, 'utf8').includes('Started KiraVideoApplication')),
    waitFor('frontend', () => httpReady(webUrl)),
    waitFor('frontend API proxy', () => httpReady(`${webUrl}/api/videos`)),
  ])
  stop.signal.throwIfAborted()
  console.log(`\nFrontend  ${webUrl}\nAPI       ${apiUrl}\nAI        ${ai ? 'on' : 'off'}\nLogs      ${logDir}`)
  console.log(windows ? 'Run stop-dev.cmd to stop the apps and development middleware.'
    : 'Press Ctrl+C to stop the apps. Development middleware stays running.')
  await new Promise((_, reject) => stop.signal.addEventListener('abort', () => reject(stop.signal.reason), { once: true }))
}

for (const signal of ['SIGINT', 'SIGTERM']) process.on(signal, () => stop.abort(interrupted))

async function supervise(ai) {
  try {
    stop.signal.throwIfAborted()
    // Race long-running build commands as well as readiness checks against shutdown.
    const aborted = new Promise((_, reject) => stop.signal.addEventListener('abort', () => reject(stop.signal.reason), { once: true }))
    await Promise.race([startDevelopment(ai), aborted])
  } catch (error) {
    if (stop.signal.reason !== interrupted) throw stop.signal.reason ?? error
  } finally {
    stop.abort()
    const running = [...children]
    for (const [child] of running) {
      if (!child.pid || child.exitCode !== null || child.signalCode !== null) continue
      if (windows) {
        const killed = spawnSync('taskkill.exe', ['/pid', String(child.pid), '/t', '/f'], { stdio: 'ignore', windowsHide: true })
        if (killed.status !== 0) child.kill()
      } else {
        try { process.kill(-child.pid, 'SIGTERM') } catch { child.kill() }
      }
    }
    await Promise.all(running.map(([, done]) => done))
    if (stop.signal.reason === interrupted) console.log(interrupted.message)
  }
}

async function main() {
  const [action, ...extra] = process.argv.slice(2)
  if (extra.length || ![undefined, '--ai', '--no-ai', '--stop', '--help'].includes(action) || action === '--help') {
    console.log('Usage: node scripts/dev.mjs [--no-ai | --stop]\nAI is on by default. --stop is available on Windows.')
    process.exitCode = action === '--help' && !extra.length ? 0 : 1
    return
  }

  let control
  if (windows) {
    try {
      control = await listenForShutdown()
    } catch (error) {
      if (error.code !== 'EADDRINUSE') throw error
      if (action !== '--stop') throw new Error('This checkout is already starting, running or stopping.')
      process.exitCode = await requestShutdown()
      if (process.exitCode === 0) console.log('Development environment stopped. Data volumes retained.')
      else console.error('The launcher could not stop Docker middleware. Check Docker and run stop-dev.cmd again.')
      return
    }
  } else if (action === '--stop') {
    throw new Error('Press Ctrl+C in the launcher terminal, then run docker compose -p kiravideo-dev -f compose.yaml stop')
  }

  try {
    if (action !== '--stop') await supervise(action !== '--no-ai')
  } finally {
    if (action === '--stop' || shutdownRequested) process.exitCode = stopMiddleware()
    control?.close()
    for (const socket of shutdownClients) socket.end(`${process.exitCode ?? 0}\n`)
  }
}

try {
  await main()
} catch (error) {
  console.error(`Development environment: ${error.message}`)
  process.exitCode = 1
}
