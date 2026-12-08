-- Cycles Protocol v0.1.24 - Reserve Lua Script
-- Atomically reserve budget across all affected scopes
--local cjson = require("cjson")

-- Parse inputs
local reservation_id = ARGV[1]
local subject_json = ARGV[2]
local action_json = ARGV[3]
local estimate_amount_raw = normalize_int(ARGV[4])
local estimate_unit = ARGV[5]
local ttl_ms = tonumber(ARGV[6])
local grace_ms = tonumber(ARGV[7])
local idempotency_key = ARGV[8]
local scope_path = ARGV[9]
local tenant = ARGV[10]
local overage_policy = ARGV[11] or "ALLOW_IF_AVAILABLE"
local metadata_json   = ARGV[12] or ""
local payload_hash    = ARGV[13] or ""
local max_extensions  = tonumber(ARGV[14]) or 10
local units_csv       = ARGV[15] or ""

if not estimate_amount_raw or compare_int(estimate_amount_raw, "0") < 0 then
    return cjson.encode({error = "INVALID_REQUEST", message = "estimate amount must be a non-negative int64"})
end

if idempotency_key ~= "" and idempotency_key ~= nil then
    local idem_key = "idem:" .. tenant .. ":reserve:" .. idempotency_key
    local existing_res_id = redis.call('GET', idem_key)

    if existing_res_id then
        -- dry_run and live reserve share the endpoint idempotency namespace. A
        -- dry_run evaluator temporarily owns the key with a marker that embeds
        -- its payload hash. Never mistake that marker for a reservation id.
        local pending_prefix = "__reserve_pending__:"
        if string.sub(existing_res_id, 1, string.len(pending_prefix)) == pending_prefix then
            local marker_body = string.sub(existing_res_id, string.len(pending_prefix) + 1)
            local separator = string.find(marker_body, ":", 1, true)
            local pending_hash = separator and string.sub(marker_body, 1, separator - 1) or marker_body
            if payload_hash ~= "" and pending_hash ~= "" and pending_hash ~= payload_hash then
                return cjson.encode({error = "IDEMPOTENCY_MISMATCH"})
            end
            return cjson.encode({error = "IDEMPOTENCY_PENDING"})
        end
        -- The shared endpoint key stores a UUID for live reserve and a JSON body
        -- for dry-run. A JSON value therefore proves that this live request changed
        -- dry_run, even when the independently-evicted :hash companion is absent.
        if string.match(existing_res_id, "^%s*{") then
            return cjson.encode({error = "IDEMPOTENCY_MISMATCH"})
        end
        -- Spec MUST: detect payload mismatch on idempotent replay
        if payload_hash ~= "" then
            local stored_hash = redis.call('GET', idem_key .. ':hash')
            if stored_hash and stored_hash ~= payload_hash then
                return cjson.encode({error = "IDEMPOTENCY_MISMATCH"})
            end
        end
        -- remaining_ttl_ms is a volatile response observation (spec
        -- v0.1.25.16): replays MUST NOT carry the stored value. Return the
        -- reservation state and a fresh TIME snapshot so the Java layer can
        -- recompute it from the ORIGINAL expires_at (0 when no longer ACTIVE).
        local replay_vals = redis.call('HMGET', 'reservation:res_' .. existing_res_id,
            'reserve_response_json', 'state')
        local rt = redis.call('TIME')
        local rnow = tonumber(rt[1]) * 1000 + math.floor(tonumber(rt[2]) / 1000)
        return cjson.encode({
            reservation_id = existing_res_id,
            idempotency_key = idempotency_key,
            response_snapshot = replay_vals[1],
            reservation_state = replay_vals[2],
            server_now_ms = rnow,
            response_cache_ttl_ms = redis.call('PTTL', idem_key)
        })
    end

    -- Rolling-upgrade bridge for dry-run results written before live and dry-run
    -- began sharing the reserve endpoint namespace. Legacy entries expire within
    -- 24 hours. Their presence proves this live request changed dry_run, including
    -- the hashless legacy case, so it must be rejected rather than charged.
    local legacy_dry_run_key = "idem:" .. tenant .. ":dry_run:" .. idempotency_key
    if redis.call('GET', legacy_dry_run_key) then
        return cjson.encode({error = "IDEMPOTENCY_MISMATCH"})
    end
end
-- Governance CASCADE SEMANTICS Rule 2 (cycles-governance-admin-v0.1.25):
-- once the owning tenant's CLOSED flip is durable, any reservation
-- create/commit/release/extend MUST be rejected with 409 TENANT_CLOSED,
-- regardless of the child's own status and even before the close cascade
-- reaches this child or revokes API keys (Mode B invariant (a)). Checked
-- INSIDE the script — like the BUDGET_FROZEN/BUDGET_CLOSED guards below —
-- so the guard is atomic with the budget mutations: Redis executes scripts
-- serially, so a request observed after the flip can never partially
-- succeed. The tenant record is written by the admin plane to the shared
-- Redis ("tenant:<id>" JSON, status field); ABSENCE of the record
-- (runtime-only deployment, no governance plane) means no restriction,
-- but a PRESENT record that cannot be decoded into an object with a
-- valid TenantStatus (ACTIVE|SUSPENDED|CLOSED) FAILS CLOSED
-- (INTERNAL_ERROR, no mutation) — matching the
-- admin plane's TenantRepository, which propagates parse failures instead
-- of treating a corrupt governance record as an open tenant.
-- Sits after the idempotency block above: a replay re-observes a mutation
-- that succeeded BEFORE the flip, mirroring how the budget status guards
-- also sit after replay handling.
local tenant_default_policy = nil
if tenant ~= nil and tenant ~= "" then
    local tenant_json = redis.call('GET', 'tenant:' .. tenant)
    if tenant_json then
        local ok_tenant, tenant_rec = pcall(cjson.decode, tenant_json)
        if not ok_tenant or type(tenant_rec) ~= 'table' or type(tenant_rec['status']) ~= 'string' then
            return cjson.encode({error = "INTERNAL_ERROR", message = "Malformed tenant record: tenant:" .. tenant})
        end
        -- Absent, JSON null and "" mean "no tenant default". Any other non-string value is kept
        -- as an invalid marker so it fails validation if (and only if) the tenant level is selected.
        local tenant_policy = tenant_rec['default_commit_overage_policy']
        if tenant_policy ~= nil and tenant_policy ~= cjson.null and tenant_policy ~= '' then
            if type(tenant_policy) == 'string' then
                tenant_default_policy = tenant_policy
            else
                tenant_default_policy = '<' .. type(tenant_policy) .. '>'
            end
        end
        if tenant_rec['status'] == 'CLOSED' then
            return cjson.encode({error = "TENANT_CLOSED", tenant = tenant})
        end
        -- Governance tenant status SUSPENDED: "Read-only, no new
        -- reservations ... existing active reservations can still
        -- commit/release". New budget claims (reserve, direct-debit event)
        -- are rejected here. Existing reservations can still commit or release.
        if tenant_rec['status'] == 'SUSPENDED' then
            return cjson.encode({error = "TENANT_SUSPENDED", tenant = tenant})
        end
        if tenant_rec['status'] ~= 'ACTIVE' and tenant_rec['status'] ~= 'SUSPENDED' then
            -- The governance TenantStatus enum is a closed set (ACTIVE|
            -- SUSPENDED|CLOSED) and the cascade revision explicitly
            -- introduces no new status values as a wire-compat guarantee,
            -- so an unknown status (e.g. "CLOZED", lowercase "closed")
            -- cannot be a legitimate future value under the current
            -- contract - it is corruption. Fail closed like the other
            -- malformed shapes.
            return cjson.encode({error = "INTERNAL_ERROR", message = "Malformed tenant record: tenant:" .. tenant})
        end
    end
end

-- Parse affected scopes (fixed args end at ARGV[15]; scopes start at ARGV[16])
local affected_scopes = {}
for i = 16, #ARGV do
    table.insert(affected_scopes, ARGV[i])
end

-- Commit overage policy RESOLUTION (cycles-protocol-v0 0.1.25.19). The policy argument is an
-- explicit request policy or "INHERIT". An inherited policy comes from the deepest derived
-- scope whose budget in this unit sets commit_overage_policy, else the tenant record's
-- default_commit_overage_policy (read above, in this script), else ALLOW_IF_AVAILABLE. Only
-- the selected value is validated, after the replay branch has already returned.
if overage_policy == "INHERIT" then
    local resolved = nil
    for i = #affected_scopes, 1, -1 do
        local budget_policy = redis.call('HGET', "budget:" .. affected_scopes[i] .. ":" .. estimate_unit,
            'commit_overage_policy')
        if budget_policy and budget_policy ~= "" then
            resolved = budget_policy
            break
        end
    end
    overage_policy = resolved or tenant_default_policy or "ALLOW_IF_AVAILABLE"
end
if overage_policy ~= "REJECT"
   and overage_policy ~= "ALLOW_IF_AVAILABLE"
   and overage_policy ~= "ALLOW_WITH_OVERDRAFT" then
    return cjson.encode({error = "INVALID_REQUEST", message = "Invalid overage_policy: " .. tostring(overage_policy)})
end

local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local expires_at = now + ttl_ms

-- Check all scopes first (fail fast). Skip scopes without budgets.
-- Use HMGET to fetch all needed fields in a single call per scope.
local budgeted_scopes = {}
local pre_budget_state = {}  -- pre-mutation state for transition detection in events
for _, scope in ipairs(affected_scopes) do
    local budget_key = "budget:" .. scope .. ":" .. estimate_unit
    local vals = redis.call('HMGET', budget_key, 'status', 'remaining', 'debt', 'is_over_limit', 'overdraft_limit')

    -- Skip scopes without a budget (all fields nil means key doesn't exist)
    if vals[1] ~= false or vals[2] ~= false or vals[3] ~= false or vals[4] ~= false then
        table.insert(budgeted_scopes, scope)

        local budget_status = vals[1] or 'ACTIVE'
        local remaining = normalize_int(vals[2] or "0")
        local debt = normalize_int(vals[3] or "0")
        local is_over_limit = vals[4]
        pre_budget_state[scope] = {remaining = remaining, is_over_limit = (is_over_limit == "true")}

        if budget_status == 'FROZEN' then
            return cjson.encode({error = "BUDGET_FROZEN", scope = scope})
        end
        if budget_status == 'CLOSED' then
            return cjson.encode({error = "BUDGET_CLOSED", scope = scope})
        end
        if is_over_limit == "true" then
            return cjson.encode({error = "OVERDRAFT_LIMIT_EXCEEDED", scope = scope, message = "Scope is over-limit, no new reservations allowed"})
        end
        local overdraft_limit = normalize_int(vals[5] or "0")
        if compare_int(debt, "0") > 0 and compare_int(overdraft_limit, "0") == 0 then
            return cjson.encode({error = "DEBT_OUTSTANDING", scope = scope, debt = debt})
        end
        if compare_int(remaining, estimate_amount_raw) < 0 then
            return cjson.encode({error = "BUDGET_EXCEEDED", scope = scope, remaining = remaining, requested = estimate_amount_raw})
        end
    end
end

-- At least one scope must have a budget.
-- Distinguish "wrong unit" from "truly missing": probe known units for each affected scope.
-- If any scope has a budget at a different unit, return UNIT_MISMATCH with the stored unit(s)
-- so the client can self-correct. Otherwise return BUDGET_NOT_FOUND.
if #budgeted_scopes == 0 then
    if units_csv ~= "" then
        for _, scope in ipairs(affected_scopes) do
            local expected_units = {}
            for unit_alt in string.gmatch(units_csv, "[^,]+") do
                if unit_alt ~= estimate_unit then
                    if redis.call('EXISTS', "budget:" .. scope .. ":" .. unit_alt) == 1 then
                        table.insert(expected_units, unit_alt)
                    end
                end
            end
            if #expected_units > 0 then
                return cjson.encode({
                    error = "UNIT_MISMATCH",
                    scope = scope,
                    requested_unit = estimate_unit,
                    expected_units = expected_units
                })
            end
        end
    end
    return cjson.encode({error = "BUDGET_NOT_FOUND", scope = affected_scopes[#affected_scopes]})
end

-- All checks passed - reserve across budgeted scopes only
for _, scope in ipairs(budgeted_scopes) do
    local budget_key = "budget:" .. scope .. ":" .. estimate_unit
    redis.call('HINCRBY', budget_key, 'reserved', estimate_amount_raw)
    redis.call('HINCRBY', budget_key, 'remaining', negate_int(estimate_amount_raw))
end

-- Create reservation
local reservation_key = "reservation:res_" .. reservation_id
redis.call('HMSET', reservation_key,
    'reservation_id', reservation_id,
    'tenant', tenant,
    'state', 'ACTIVE',
    'subject_json', subject_json,
    'action_json', action_json,
    'estimate_amount', estimate_amount_raw,
    'estimate_unit', estimate_unit,
    'scope_path', scope_path,
    'affected_scopes', cjson.encode(affected_scopes),
    'created_at', now,
    'expires_at', expires_at,
    'grace_ms', grace_ms,
    'idempotency_key', idempotency_key,
    'overage_policy', overage_policy,
    'metadata_json', metadata_json,
    'budgeted_scopes', cjson.encode(budgeted_scopes),
    'max_extensions', max_extensions,
    'extension_count', 0
)

-- Add to reservation index
redis.call('ZADD', 'reservation:ttl', expires_at, reservation_id)

-- Dual-write the optional per-tenant created_at index on every new writer,
-- including while reads remain feature-disabled during a rolling upgrade.
-- The index is an optimization, so corruption must not turn an otherwise
-- successful reservation into a partial mutation. A failed ZADD or malformed
-- readiness counter deletes metadata, forcing readers onto the authoritative
-- full-SCAN path until the restartable backfill repairs it.
local created_index_key = 'reservation:idx:' .. tenant .. ':created_at_ms'
local created_meta_key = 'reservation:idxmeta:' .. tenant .. ':created_at_ms'
local index_result = redis.pcall('ZADD', created_index_key, now, reservation_id)
if type(index_result) == 'table' and index_result.err then
    redis.call('DEL', created_meta_key)
else
    local meta_type = redis.call('TYPE', created_meta_key).ok
    if meta_type == 'hash' and redis.call('HGET', created_meta_key, 'state') == 'READY' then
        local count_result = redis.pcall('HINCRBY', created_meta_key, 'expected_count', index_result)
        if type(count_result) == 'table' and count_result.err then
            redis.call('DEL', created_meta_key)
        end
    elseif meta_type ~= 'none' and meta_type ~= 'hash' then
        redis.call('DEL', created_meta_key)
    end
end

-- After successful reservation, store idempotency mapping
if idempotency_key ~= "" and idempotency_key ~= nil then
    local idem_key = "idem:" .. tenant .. ":reserve:" .. idempotency_key
    -- Minimum 24h TTL to avoid premature idempotency key recycling on short-lived reservations
    local idem_ttl = math.max(ttl_ms + grace_ms, 86400000)
    redis.call('PSETEX', idem_key, idem_ttl, reservation_id)
    -- Store payload hash for idempotency mismatch detection (spec MUST)
    if payload_hash ~= "" then
        redis.call('PSETEX', idem_key .. ':hash', idem_ttl, payload_hash)
    end
end

-- Collect balance snapshots for all budgeted scopes (avoids post-operation Java round-trips)
local balances = {}
for _, scope in ipairs(budgeted_scopes) do
    local budget_key = "budget:" .. scope .. ":" .. estimate_unit
    local b = redis.call('HMGET', budget_key, 'remaining', 'reserved', 'spent', 'allocated', 'debt', 'overdraft_limit', 'is_over_limit')
    local pre = pre_budget_state[scope] or {}
    table.insert(balances, {
        scope = scope,
        remaining = normalize_int(b[1] or "0"),
        reserved = normalize_int(b[2] or "0"),
        spent = normalize_int(b[3] or "0"),
        allocated = normalize_int(b[4] or "0"),
        debt = normalize_int(b[5] or "0"),
        overdraft_limit = normalize_int(b[6] or "0"),
        is_over_limit = (b[7] == "true"),
        pre_remaining = pre.remaining or "0",
        pre_is_over_limit = pre.is_over_limit or false
    })
end

local response = cjson.encode({
    reservation_id = reservation_id,
    state = "ACTIVE",
    expires_at = tostring(expires_at),
    -- Remaining lease at evaluation = the granted (possibly tenant-capped)
    -- ttl, measured on the same Redis TIME snapshot that set expires_at.
    remaining_ttl_ms = ttl_ms,
    affected_scopes = affected_scopes,
    balances = balances,
    -- Redis cjson emits numbers with only 14 significant digits. Preserve the
    -- protocol int64 exactly by snapshotting the original decimal argument.
    estimate_amount = estimate_amount_raw,
    estimate_unit = estimate_unit,
    scope_path = scope_path,
    caps_json = redis.call('HGET', 'budget:' .. scope_path .. ':' .. estimate_unit, 'caps_json')
})
-- Durable source for exact idempotent replay. Unlike the fast body cache,
-- this snapshot is committed atomically with the budget mutation.
redis.call('HSET', reservation_key, 'reserve_response_state', 'PENDING')
if idempotency_key ~= "" and idempotency_key ~= nil then
    redis.call('HSET', reservation_key, 'reserve_response_json', response)
end
return response
