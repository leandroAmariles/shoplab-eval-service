# shoplab-eval-service

Servicio de historial de ejecuciones de evaluación RAG y consola `admin-eval` de ShopLab Helpdesk (LAB-130, ADR-0035).

## Responsabilidades

- Persistencia inmutable del historial de corridas de evaluación (`POST /api/eval/runs`, `GET /api/eval/runs/{runId}`) protegida por `X-Eval-Token`.
- Lectura de la configuración activa del asistente (`GET /api/eval/settings`) desde `chat-service` (`GET /api/assistant/settings`) mediante la interfaz HTTP reactiva generada por `shoplab-contracts`.
- Consultas históricas y comparación de ejecuciones para la pantalla `/admin-eval` (`GET /api/eval/history/runs`, `/runs/{runId}`, `/compare`).
- Base de datos PostgreSQL propia (`eval`, esquema `eval`, migraciones `db/migration/eval`).

## Persistencia: R2DBC por defecto y JDBC como vuelta atrás

El historial se lee y se guarda sin bloquear ningún hilo (R2DBC, `DatabaseClient`, ADR-0041). La propiedad
`shoplab.persistence.mode` elige los adaptadores; no hay otra forma de cambiarlos.

| Modo | Adaptadores | Cuándo |
|---|---|---|
| `r2dbc` (por defecto) | `R2dbcEvalRunStoreAdapter`, `R2dbcEvalHistoryAdapter` | funcionamiento normal |
| `jdbc` | `JdbcEvalRunStoreAdapter`, `JdbcEvalHistoryAdapter` (en el subpaquete `jdbc`, sobre `BlockingCalls`) | vuelta atrás mientras no se retire JDBC |

El valor se fija con `SHOPLAB_PERSISTENCE_MODE` (`jdbc` o `r2dbc`, sin distinguir mayúsculas). Cualquier otro valor
impide el arranque con un mensaje que lo dice. Al arrancar el servicio registra `Persistence mode: <modo>`.

**Volver atrás**: `SHOPLAB_PERSISTENCE_MODE=jdbc` en el `ConfigMap` del servicio y reiniciar. No cambia el esquema ni los
datos: los dos modos leen y escriben las mismas tablas y dan los mismos resultados (`CrossModeTests`). En `dev` el
`kustomization.yaml` de `shoplab-infra` lo fija en `jdbc` hasta activar R2DBC.

### Variables

| Variable | Para qué | Por defecto |
|---|---|---|
| `R2DBC_URL` | conexión reactiva (modo `r2dbc`, y la disponibilidad en los dos modos) | `r2dbc:postgresql://localhost:5432/eval` |
| `POSTGRES_URL` | conexión JDBC de Flyway (siempre) y de los adaptadores del modo `jdbc` | `jdbc:postgresql://localhost:5432/eval` |
| `POSTGRES_USER` / `POSTGRES_PASSWORD` | usuario y contraseña de las dos conexiones | `eval` / solo para local |

Flyway migra al arrancar, en código y antes de que el pool reactivo abra una conexión (`ModuleSchemaMigrator`, con una
conexión propia sin pool). En modo `r2dbc` no existe ningún bean `DataSource`; en modo `jdbc` lo declara
`JdbcPersistenceConfig` con un pool Hikari.

### Disponibilidad, métricas y trazas

- `readiness` incluye `r2dbc` **en los dos modos**: depende de `R2DBC_URL` y no vigila el pool JDBC en modo `jdbc`.
  Con la base inalcanzable el servicio sigue vivo (`liveness`) pero deja de estar listo (503).
- `/actuator/prometheus` publica `r2dbc_pool_acquired_connections`, `r2dbc_pool_idle_connections` y
  `r2dbc_pool_pending_connections`.
- Cada consulta es un span de la traza de su petición (`r2dbc-proxy` + OpenTelemetry), sin los valores de los
  parámetros. La exportación OTLP está **apagada**: no se declara ningún `endpoint` y `management.otlp.metrics.export.enabled`
  es `false`. Para verlas hay que configurar el `endpoint` de OTLP a propósito.

### Retirar JDBC

Cuando ningún entorno use el modo `jdbc` (LAB-142): borrar el paquete `infrastructure/out/persistence/jdbc`, `BlockingCalls`
y `shared/infrastructure/out/blocking`, y las dependencias `spring-boot-starter-jdbc` y `postgresql`; `DatabaseConfig`
conserva solo Flyway. En las pruebas, la regla `noJdbcOutsideFlyway(...)` de `ReactivePersistenceArchitectureTests` pasa a
la sobrecarga sin parámetros `noJdbcOutsideFlyway()` y se quitan los dos `*JdbcModeTests`, `JdbcModePortContractTests` y
`CrossModeTests`.

## Construcción y verificación

```bash
GITHUB_TOKEN=... ./mvnw -B -ntp -s .mvn/ci-settings.xml verify
GITHUB_TOKEN=... docker build --secret id=github_token,env=GITHUB_TOKEN -t eval-service .
```
