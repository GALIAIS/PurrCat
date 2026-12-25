import path from "node:path";
import {extractHubPlanTitle} from "./agy-session-files.mjs";
import {normalizePlanStepStatus, parsePlanSteps, parsePlanChecklist, advancePlanFocus} from "./plan-progress.mjs";
import {derivedToolDiffBlocks, toolInputEchoTexts, toolInputObject, toolOutputTextWithoutEchoTexts} from "./tool-details.mjs";
import {
  normalizeAcpMetaToolName,
  terminalToolStatus,
  isAcpMetaToolName,
  isSoftNetworkReply,
  isSoftAgentErrorReply,
  isSyntheticInterruptMessageText,
  isSyntheticNonUserMessageText,
  stripSyntheticTurnBleed,
  isDuplicateErrorAgentText,
  stripSoftErrorPrefix,
  extractHttpStatusFromSoftError,
  splitTrailingSoftAgentError,
  deduplicateTimelineThoughts,
  computeUnifiedDiff,
} from "./acp-driver.mjs";

export function commitTurnStep(turn) {
  if (!turn) return;
  if (turn.currentThought && !turn.currentThought.completedAtMs) {
    turn.currentThought.completedAtMs = Date.now();
  }
  turn.currentThought = null;
  turn.currentMessage = null;
  turn.committedTextLength = String(turn.text || "").length;
  turn.committedThoughtCount = Array.isArray(turn.thoughts) ? turn.thoughts.length : 0;
  turn.committedTimelineLength = Array.isArray(turn.timelineOrder) ? turn.timelineOrder.length : 0;
  turn.committedThoughtSeq = turn.nextThoughtSeq || 0;
  turn.committedAgentSeq = turn.nextAgentSeq || 0;
}

export function rollbackUncommittedTurnStep(turn) {
  if (!turn) return;
  turn.currentThought = null;
  turn.currentMessage = null;
  turn.softError = null;
  const cText = typeof turn.committedTextLength === "number" ? turn.committedTextLength : 0;
  const cThoughts = typeof turn.committedThoughtCount === "number" ? turn.committedThoughtCount : 0;
  const cTimeline = typeof turn.committedTimelineLength === "number" ? turn.committedTimelineLength : 0;
  turn.text = String(turn.text || "").slice(0, cText);
  if (Array.isArray(turn.thoughts) && turn.thoughts.length > cThoughts) {
    turn.thoughts.splice(cThoughts);
  }
  if (Array.isArray(turn.timelineOrder) && turn.timelineOrder.length > cTimeline) {
    turn.timelineOrder.splice(cTimeline);
  }
  if (typeof turn.committedThoughtSeq === "number") {
    turn.nextThoughtSeq = turn.committedThoughtSeq;
  }
  if (typeof turn.committedAgentSeq === "number") {
    turn.nextAgentSeq = turn.committedAgentSeq;
  }
  turn.stepFirstTokenAt = 0;
  turn.stepLastTokenAt = 0;
  turn.stepOutChars = 0;
  turn.stepThoughtChars = 0;
}

function rebuildTurnAgentText(turn) {
  if (!turn || !Array.isArray(turn.timelineOrder)) return "";
  return turn.timelineOrder
    .filter(e => e && e.type === "agent" && e.ref && typeof e.ref.text === "string")
    .map(e => e.ref.text)
    .join("");
}

/**
 * 从当前轮次（拦截到的单块软错、分片拼成的软错气泡、或末尾拼接的 `\n⚠ ...` 软错）中提取并剥离错误，
 * 确保软错不会作为普通助手正文落盘，同时完整保留其之前的思考/工具/正常进度回复。
 */
export function extractTurnSoftError(turn, replyText = "") {
  if (turn?.softError) {
    const found = turn.softError;
    turn.softError = null;
    return found;
  }
  if (turn && Array.isArray(turn.timelineOrder) && turn.timelineOrder.length > 0) {
    for (let i = turn.timelineOrder.length - 1; i >= 0; i--) {
      const entry = turn.timelineOrder[i];
      if (!entry || entry.type !== "agent" || !entry.ref) continue;
      const segText = String(entry.ref.text || "");
      if (isSoftAgentErrorReply(segText)) {
        turn.timelineOrder.splice(i, 1);
        if (turn.currentMessage === entry.ref) turn.currentMessage = null;
        turn.text = rebuildTurnAgentText(turn);
        return {
          raw: segText.trim(),
          message: stripSoftErrorPrefix(segText) || segText.trim(),
          retryable: isSoftNetworkReply(segText),
          httpStatus: extractHttpStatusFromSoftError(segText),
          trimmedReplyText: turn.text,
        };
      }
      const split = splitTrailingSoftAgentError(segText);
      if (split) {
        entry.ref.text = split.body;
        turn.text = rebuildTurnAgentText(turn);
        return {
          raw: split.rawError,
          message: split.error,
          retryable: isSoftNetworkReply(split.rawError),
          httpStatus: extractHttpStatusFromSoftError(split.rawError),
          trimmedReplyText: turn.text,
        };
      }
      break;
    }
  }
  const rawReply = String(replyText || "");
  if (isSoftAgentErrorReply(rawReply)) {
    if (turn) turn.text = "";
    return {
      raw: rawReply.trim(),
      message: stripSoftErrorPrefix(rawReply) || rawReply.trim(),
      retryable: isSoftNetworkReply(rawReply),
      httpStatus: extractHttpStatusFromSoftError(rawReply),
      trimmedReplyText: "",
    };
  }
  const splitReply = splitTrailingSoftAgentError(rawReply);
  if (splitReply) {
    if (turn) turn.text = splitReply.body;
    return {
      raw: splitReply.rawError,
      message: splitReply.error,
      retryable: isSoftNetworkReply(splitReply.rawError),
      httpStatus: extractHttpStatusFromSoftError(splitReply.rawError),
      trimmedReplyText: splitReply.body,
    };
  }
  return null;
}

/** 将轮次内已产生的思考/工具/计划/回执/引导用户消息/正常正文转为持久化消息条目（纯函数，可用于终态落盘与运行中热重载快照）。 */
export function serializeTurnTimelineEntries(turn, doneAt, turnStartMs, {errorMessage = "", cancelled = false, settleStatus = true} = {}) {
  let thoughtIdx = 0;
  let agentIdx = 0;
  let replySaved = false;
  const unfinishedStatus = cancelled ? "declined" : errorMessage ? "failed" : "completed";
  const cleanedTimeline = deduplicateTimelineThoughts(turn?.timelineOrder || []);
  let committedTurnAgentTexts = [];
  const entries = [];
  for (const entry of cleanedTimeline) {
    if (entry.type === "user") {
      const u = entry.ref;
      if (u && (u.text || (Array.isArray(u.images) && u.images.length > 0) || Number(u.imageCount) > 0)) {
        entries.push({
          id: u.id || `user-${doneAt}`,
          role: "user",
          text: String(u.text || ""),
          imageCount: Number(u.imageCount) || (Array.isArray(u.images) ? u.images.length : 0),
          ...(Array.isArray(u.images) && u.images.length ? {images: u.images} : {}),
          ts: u.ts || doneAt,
        });
        // 原生引导切分新用户片段：后续回复仅在当前引导片段内做前缀去重，并单独统计当前片段正文。
        committedTurnAgentTexts = [];
      }
    } else if (entry.type === "thought") {
      const th = entry.ref;
      const cleaned = String(th.text || "").trim();
      if (cleaned) {
        entries.push({
          id: th.id || `thought-${doneAt}-${thoughtIdx++}`,
          role: "thought",
          text: cleaned,
          startedAtMs: th.startedAtMs || turnStartMs,
          completedAtMs: th.completedAtMs || (settleStatus ? doneAt : null),
          ts: th.startedAtMs || doneAt,
        });
      }
    } else if (entry.type === "agent") {
      const ag = entry.ref;
      const rawAgentText = stripSyntheticTurnBleed(ag?.text ?? entry.text);
      const split = splitTrailingSoftAgentError(rawAgentText);
      const candidateText = split ? split.body : rawAgentText;
      const deduped = deduplicateTurnAgentSegment(candidateText, committedTurnAgentTexts);
      const isNoise = !deduped ||
        isSoftAgentErrorReply(deduped) ||
        isSyntheticInterruptMessageText(deduped) ||
        (errorMessage && isDuplicateErrorAgentText(deduped, errorMessage));
      if (!isNoise) {
        committedTurnAgentTexts.push(deduped);
        entries.push({
          id: ag?.id || entry.id || `agent-${doneAt}-${agentIdx++}`,
          role: "agent",
          text: deduped,
          ts: ag?.ts || entry.ts || doneAt,
        });
        replySaved = true;
      }
    } else if (entry.type === "tool") {
      const t = entry.ref;
      entries.push({
        id: t.id,
        role: "tool",
        name: t.name,
        kind: t.kind || "",
        command: t.command,
        cwd: t.cwd,
        input: t.input || "",
        result: t.result || "",
        diffs: Array.isArray(t.diffs) && t.diffs.length ? t.diffs : undefined,
        exitCode: typeof t.exitCode === "number" ? t.exitCode : undefined,
        status: settleStatus && t.status === "running" ? unfinishedStatus : t.status,
        durationMs: t.durationMs,
        ts: t.ts || doneAt,
      });
    } else if (entry.type === "plan") {
      const p = entry.ref;
      if (p.text && p.text.trim()) {
        entries.push({
          id: p.id,
          role: "plan",
          title: p.title,
          text: p.text,
          filePath: p.filePath,
          status: p.status || "completed",
          requestFeedback: Boolean(p.requestFeedback),
          summary: p.summary || undefined,
          artifactType: p.artifactType || "plan",
          ts: p.ts || doneAt,
        });
      }
    } else if (entry.type === "receipt") {
      const r = entry.ref;
      entries.push({
        id: r.id,
        role: "receipt",
        kind: r.kind || "question",
        title: r.title || "交互记录",
        entries: Array.isArray(r.entries) ? r.entries : [],
        status: r.status || "completed",
        ts: r.ts || doneAt,
      });
    }
  }
  return {entries, replySaved, committedTurnAgentTexts};
}

/** 将轮次内已产生的思考/工具/计划/回执/引导用户消息/正常正文幂等持久化至会话记录，自动剔除软错误、合成中断占位及与报错重复的文本片段。 */
export function persistTurnTimelineEntries(record, turn, doneAt, turnStartMs, {errorMessage = "", cancelled = false} = {}) {
  if (turn?.timelinePersisted) {
    return {
      replySaved: Boolean(turn.hasPersistedReply),
      committedTurnAgentTexts: Array.isArray(turn.persistedCommittedAgentTexts) ? turn.persistedCommittedAgentTexts : [],
    };
  }
  const {entries, replySaved, committedTurnAgentTexts} = serializeTurnTimelineEntries(turn, doneAt, turnStartMs, {
    errorMessage,
    cancelled,
    settleStatus: true,
  });
  const existingIds = new Set((record.messages || []).map(m => m?.id).filter(Boolean));
  for (const item of entries) {
    if (item.id && existingIds.has(item.id)) continue;
    if (item.id) existingIds.add(item.id);
    record.messages.push(item);
  }
  if (turn?.hasPlanUpdate && Array.isArray(turn.planSteps)) {
    record.plan = turn.planSteps; record.planExplanation = turn.planExplanation || null; record.planUserMsgId = turn.latestUserMsgId || turn.userMsgId || null;
  } else {
    record.plan = []; record.planExplanation = null; record.planUserMsgId = null;
  }
  if (turn) {
    turn.timelinePersisted = true;
    turn.hasPersistedReply = replySaved;
    turn.persistedCommittedAgentTexts = committedTurnAgentTexts;
  }
  return {replySaved, committedTurnAgentTexts};
}

/** Failure and cancellation share the same timeline. Some CLI drivers only provide a text buffer. */
export function persistPartialTurn(record, turn, now, startedAt, errorMessage) {
  if (turn.timelinePersisted) return;
  if (turn.timelineOrder?.length) {
    persistTurnTimelineEntries(record, turn, now, startedAt, {cancelled: !errorMessage, errorMessage});
    return;
  }
  const usable = text => text && !isSyntheticInterruptMessageText(text) &&
    !(errorMessage && isDuplicateErrorAgentText(text, errorMessage));
  if (!usable(turn.text) || isSoftAgentErrorReply(turn.text)) return;
  const raw = stripSyntheticTurnBleed(turn.text);
  const text = splitTrailingSoftAgentError(raw)?.body ?? raw;
  if (text.trim() && usable(text)) {
    record.messages.push({id: `agent-${now}`, role: "agent", text, ts: now});
    turn.timelinePersisted = true;
    turn.hasPersistedReply = true;
  }
}

/** 原生轮内引导成功时关闭当前流式思考/正文气泡、将引导用户消息按严格时间顺序写入 timelineOrder，并广播 `steer-applied` 边界事件。 */
export function recordInTurnSteerMessage(notify, record, activeTurn, agentId, {userMsgId, text, savedImages, now}) {
  if (activeTurn.currentThought) {
    activeTurn.currentThought.completedAtMs ||= now;
    activeTurn.currentThought = null;
    notify("agent/event", {
      agentId,
      sessionId: record.id,
      turnId: activeTurn.turnId,
      kind: "acp-update",
      update: {sessionUpdate: "agent_thought_complete"},
    });
  }
  if (activeTurn.currentMessage || activeTurn.currentMessageFilter) {
    if (activeTurn.currentMessageFilter) {
      const tail = activeTurn.currentMessageFilter.flush();
      activeTurn.currentMessageFilter = null;
      if (tail && activeTurn.currentMessage) {
        activeTurn.currentMessage.text += tail;
        activeTurn.text += tail;
      }
    }
    activeTurn.currentMessage = null;
    notify("agent/event", {
      agentId,
      sessionId: record.id,
      turnId: activeTurn.turnId,
      kind: "acp-update",
      update: {sessionUpdate: "agent_message_complete"},
    });
  }
  activeTurn.timelineOrder.push({
    type: "user",
    ref: {
      id: userMsgId,
      role: "user",
      text,
      imageCount: savedImages.length,
      images: savedImages,
      ts: now,
    },
  });
  commitTurnStep(activeTurn);
  activeTurn.latestUserMsgId = userMsgId;
  record.preview = text.trim().slice(0, 120);
  record.updatedAt = now;
  notify("agent/event", {
    agentId,
    sessionId: record.id,
    turnId: activeTurn.turnId,
    kind: "steer-applied",
    messageId: userMsgId,
  });
}

/** 读取历史会话时自动升级旧版以 `role: "agent"` 落盘的软错误为错误 Notice，并剔除合成中断/非用户占位与重复报错文本。 */
export function normalizeStoredHubMessages(list) {
  if (!Array.isArray(list) || list.length === 0) return [];
  const pass1 = [];
  for (const msg of list) {
    if (!msg || typeof msg !== "object") continue;
    if (msg.role === "user") {
      const hasImages = Number(msg.imageCount) > 0 || (Array.isArray(msg.images) && msg.images.length > 0);
      if (!hasImages && isSyntheticNonUserMessageText(msg.text)) continue;
      pass1.push(msg);
      continue;
    }
    if (msg.role === "agent" && typeof msg.text === "string") {
      const cleanBleed = stripSyntheticTurnBleed(msg.text);
      if (!cleanBleed.trim() || isSyntheticInterruptMessageText(cleanBleed)) continue;
      const normalizedMsg = cleanBleed === msg.text ? msg : {...msg, text: cleanBleed};
      if (isSoftAgentErrorReply(normalizedMsg.text)) {
        pass1.push({
          id: normalizedMsg.id,
          role: "notice",
          text: stripSoftErrorPrefix(normalizedMsg.text) || normalizedMsg.text.trim(),
          error: true,
          ts: normalizedMsg.ts,
        });
        continue;
      }
      const split = splitTrailingSoftAgentError(normalizedMsg.text);
      if (split) {
        pass1.push({...normalizedMsg, text: split.body});
        pass1.push({
          id: `${normalizedMsg.id || "agent"}-err`,
          role: "notice",
          text: split.error,
          error: true,
          ts: normalizedMsg.ts,
        });
        continue;
      }
      pass1.push(normalizedMsg);
      continue;
    } else if (msg.role === "notice" && msg.error && typeof msg.text === "string") {
      const stripped = stripSoftErrorPrefix(msg.text);
      if (stripped && stripped !== msg.text) {
        pass1.push({...msg, text: stripped});
        continue;
      }
    }
    pass1.push(msg);
  }
  const out = [];
  let cursor = 0;
  while (cursor < pass1.length) {
    if (pass1[cursor]?.role === "user") {
      out.push(pass1[cursor]);
      cursor++;
    }
    const segStart = cursor;
    while (cursor < pass1.length && pass1[cursor]?.role !== "user") cursor++;
    const turnErrNotices = [];
    for (let i = segStart; i < cursor; i++) {
      const m = pass1[i];
      if (m.role === "notice" && m.error && typeof m.text === "string" && m.text.trim()) {
        turnErrNotices.push(m.text);
      }
    }
    const seenNotices = new Set();
    for (let i = segStart; i < cursor; i++) {
      const m = pass1[i];
      if (m.role === "agent" && turnErrNotices.some(err => isDuplicateErrorAgentText(m.text, err))) {
        continue;
      }
      if (m.role === "notice" && typeof m.text === "string") {
        const key = `${Boolean(m.error)}:${m.text.trim()}`;
        if (seenNotices.has(key)) continue;
        seenNotices.add(key);
      }
      out.push(m);
    }
  }
  return out;
}

function deduplicateTurnAgentSegment(rawText, priorTexts = []) {
  let text = String(rawText || "").trim();
  if (!text) return "";
  for (const prior of priorTexts) {
    const cleanPrior = String(prior || "").trim();
    if (!cleanPrior) continue;
    if (text === cleanPrior) return "";
    if (cleanPrior.length >= 12 && text.startsWith(cleanPrior)) {
      text = text.slice(cleanPrior.length).trim();
      if (!text) return "";
    }
  }
  return text;
}

export function upsertTurnPlan(turn, planObj) {
  const key = planObj.filePath || planObj.id;
  const existing = turn.planMap.get(key);
  if (existing) {
    Object.assign(existing, planObj);
  } else {
    const rec = {...planObj, ts: Date.now()};
    turn.planMap.set(key, rec);
    turn.timelineOrder.push({type: "plan", ref: rec});
  }
}

export function recordTurnPlanUpdate(turn, upd) {
  turn.serverAccepted = true;
  const planMd = typeof upd.markdown === "string" ? upd.markdown : (typeof upd.text === "string" ? upd.text : (typeof upd.plan === "string" ? upd.plan : ""));
  const artifactType = upd.artifactType || (/^task\.md$/i.test(path.basename(String(upd.path || "").replaceAll("\\", "/"))) ? "task" : "plan");
  const steps = Array.isArray(upd.entries) || upd.clear === true ? parsePlanSteps(upd.entries)
    : artifactType === "task" && planMd.trim() ? parsePlanChecklist(planMd) : null;
  if (steps !== null) {
    turn.hasPlanUpdate = true;
    turn.planSteps = steps;
    turn.planExplanation = steps.length ? String(upd.explanation || upd.title || turn.planExplanation || "") : null;
  }
  if (planMd.trim()) {
    upsertTurnPlan(turn, {
      id: String(upd.id || `plan-${Date.now()}`),
      title: String(upd.title || extractHubPlanTitle(planMd, upd.path)),
      text: planMd,
      filePath: upd.path ? String(upd.path) : undefined,
      status: upd.requestFeedback ? "running" : "completed",
      requestFeedback: Boolean(upd.requestFeedback),
      summary: upd.summary ? String(upd.summary) : undefined,
      artifactType: String(artifactType),
    });
  }
}

/**
 * ACP clients render file edits from `content` diff blocks. Pi and some OMP edit
 * modes return the patch/diff only inside `rawOutput.details`, so synthesize the
 * block from there when the agent did not send one. Mutates the forwarded update
 * so both the transcript and the live client see the same diff.
 */
function attachDerivedToolDiffs(upd, turn, tid) {
  if (!upd || (upd.sessionUpdate !== "tool_call" && upd.sessionUpdate !== "tool_call_update")) return;
  const content = Array.isArray(upd.content) ? upd.content : [];
  if (content.some(block => String(block?.type || "").toLowerCase() === "diff" && block.path)) return;
  const cachedInput = toolInputObject(turn?.toolMap?.get(tid)?.input);
  const updateInput = toolInputObject(upd.rawInput);
  const fallbackPath = typeof cachedInput?.path === "string" && cachedInput.path
    ? cachedInput.path
    : (typeof updateInput?.path === "string" ? updateInput.path : "");
  const derived = derivedToolDiffBlocks(upd.rawOutput, fallbackPath);
  if (derived.length) upd.content = [...content, ...derived];
}

// OMP truncates start content at 4k; keep just enough to match it.
const TOOL_ECHO_CACHE_CHARS = 4096;

function cachedToolInputEchoes(rawInput) {
  return toolInputEchoTexts(rawInput).map(echo => echo.slice(0, TOOL_ECHO_CACHE_CHARS));
}

/** Only real tools commit a retry boundary. A repeated receipt may enrich the row without another journal write. */
export function recordAcpToolEvent(turn, upd, now, guard) {
  const tid = String(upd.toolCallId || `anon-${turn.toolMap.size}`);
  const start = upd.sessionUpdate === "tool_call";
  const previous = turn.toolMap.get(tid)?.status;
  const status = recordTurnToolUpdate(turn, tid, upd, now);
  if (!status) return; // Plan and focus updates remain rollbackable.
  if (start && !previous) {
    if (!turn.activeTools.size) turn.toolActiveSince = now;
    turn.activeTools.add(tid);
    if (turn.durableTurnKey) {
      try {
        guard.commitToolIntent(turn.durableTurnKey, tid, {
          name: upd.toolName || upd.name || upd.title || "", input: upd.rawInput ?? null,
        });
      } catch {}
    }
    void turn.syncAgyDbUsageLive?.();
  }
  if (status !== "running" && (!previous || previous === "running")) {
    if (upd.toolCallId) turn.activeTools.delete(tid);
    else turn.activeTools.clear();
    if (turn.durableTurnKey) {
      try {
        guard.settleToolIntent(turn.durableTurnKey, tid, {status, ok: status === "completed"});
      } catch {}
    }
    if (!turn.activeTools.size && turn.toolActiveSince) {
      const elapsed = Math.max(0, now - turn.toolActiveSince);
      turn.toolElapsedMs += elapsed;
      turn.stepToolElapsedMs = (turn.stepToolElapsedMs || 0) + elapsed;
      turn.toolActiveSince = 0;
      if (turn.awaitingNextStepStart) {
        turn.stepStartedAt = now;
        turn.stepToolElapsedMs = 0;
        turn.awaitingNextStepStart = false;
      }
    }
    if (!start && status !== "declined") void turn.scanBrainArtifacts?.();
  }
  commitTurnStep(turn);
  return status;
}

export function recordTurnToolUpdate(turn, tid, upd, now) {
  attachDerivedToolDiffs(upd, turn, tid);
  if (!turn.metaToolNames) turn.metaToolNames = new Map();
  const incomingTitle = String(upd.title || "");
  const title = isAcpMetaToolName(incomingTitle) ? incomingTitle : turn.metaToolNames.get(tid) || incomingTitle;
  const norm = normalizeAcpMetaToolName(title);
  if (!turn.metaToolIds) turn.metaToolIds = new Set();
  let rawInput = toolInputObject(upd.rawInput);
  if (turn.metaToolIds.has(tid) || isAcpMetaToolName(title)) {
    turn.metaToolIds.add(tid);
    turn.metaToolNames.set(tid, title);
    if (!turn.metaToolInputs) turn.metaToolInputs = new Map();
    if (!turn.settledMetaTools) turn.settledMetaTools = new Set();
    if (turn.settledMetaTools.has(tid)) return;
    if (rawInput) turn.metaToolInputs.set(tid, rawInput);
    const status = normalizePlanStepStatus(upd.status);
    if (!["completed", "failed", "skipped"].includes(status)) return;
    turn.settledMetaTools.add(tid);
    rawInput = turn.metaToolInputs.get(tid);
    turn.metaToolInputs.delete(tid);
    if (status !== "completed") return;
    if (rawInput) {
      if (["update_steps", "update_plan", "todowrite", "todo_write", "set_plan"].includes(norm)) {
        const arr = rawInput.steps || rawInput.plan || rawInput.todos || rawInput.entries;
        if (Array.isArray(arr)) {
          turn.hasPlanUpdate = true;
          turn.planSteps = parsePlanSteps(arr);
          turn.planExplanation = turn.planSteps.length ? String(rawInput.explanation || rawInput.summary || turn.planExplanation || "") : null;
        }
      } else if (norm === "update_focus") {
        const f = typeof rawInput.focus === "string" ? rawInput.focus : (typeof rawInput.status === "string" ? rawInput.status : "");
        if (f.trim()) turn.focusText = f.trim();
      } else if (norm === "task_boundary" && typeof rawInput.TaskName === "string") {
        turn.hasPlanUpdate = true;
        turn.planSteps = advancePlanFocus(turn.planSteps || [], rawInput.TaskName, rawInput.TaskStatus, rawInput.Mode);
        if (rawInput.TaskStatus || rawInput.Mode) turn.planExplanation = String(rawInput.TaskStatus || rawInput.Mode);
      }
    }
    return;
  }
  const existing = turn.toolMap.get(tid);
  const kindStr = String(upd.kind || existing?.kind || "").toLowerCase();
  const status = existing && existing.status !== "running"
    ? existing.status : terminalToolStatus(upd.status) || "running";
  const contentBlocks = Array.isArray(upd.content) ? upd.content : [];
  const meta = upd._meta && typeof upd._meta === "object" ? upd._meta : {};
  const terminalInfo = meta.terminal_info && typeof meta.terminal_info === "object" ? meta.terminal_info : null;
  const terminalOutputMeta = meta.terminal_output && typeof meta.terminal_output === "object" ? meta.terminal_output : null;
  const terminalOutput = typeof terminalOutputMeta?.data === "string" ? terminalOutputMeta.data : "";
  const terminalExit = meta.terminal_exit && typeof meta.terminal_exit === "object" ? meta.terminal_exit : null;
  const terminalEvent = Boolean(terminalInfo || terminalOutputMeta || terminalExit ||
    contentBlocks.some(b => String(b?.type || "").toLowerCase() === "terminal"));
  if (!turn.terminalToolIds) turn.terminalToolIds = new Set();
  if (terminalEvent) turn.terminalToolIds.add(tid);
  const terminalCall = turn.terminalToolIds.has(tid);
  const diffs = [];
  for (const b of contentBlocks) {
    if (String(b?.type || "").toLowerCase() === "diff" && b.path) {
      const oldStr = String(b.oldText || "");
      const newStr = String(b.newText || "");
      const diffText = typeof b.diff === "string" && b.diff.length > 0
        ? b.diff.slice(0, 48_000)
        : computeUnifiedDiff(b.path, oldStr, newStr);
      diffs.push({
        path: String(b.path),
        kind: b.kind ? String(b.kind) : (!oldStr && newStr ? "add" : (oldStr && !newStr ? "delete" : "update")),
        diff: diffText,
      });
    }
  }
  const inputEchoes = rawInput ? cachedToolInputEchoes(rawInput) : [];
  const cachedEchoes = Array.isArray(existing?.inputEchoes) ? existing.inputEchoes : [];
  const outputEchoes = cachedEchoes.length > 0
    ? cachedEchoes
    : inputEchoes.length > 0
      ? inputEchoes
      : cachedToolInputEchoes(toolInputObject(existing?.input));
  const outputText = toolOutputTextWithoutEchoTexts(upd.rawOutput, contentBlocks, outputEchoes);
  const inputText = upd.rawInput == null ? "" : typeof upd.rawInput === "string" ? upd.rawInput : JSON.stringify(upd.rawInput);
  // Legacy pi-acp sessions carry the shell command in `title` and put bash output/exit code in `_meta`.
  // A later update without rawInput must never overwrite a command the stream already carried.
  const explicitCommand = rawInput?.command || rawInput?.cmd || rawInput?.CommandLine;
  const command = explicitCommand || (existing?.command ? "" : (terminalCall ? commandTitleFromAcp(upd.title) : ""));
  const cwd = rawInput?.cwd || rawInput?.Cwd || terminalInfo?.cwd;
  const terminalExitCode = typeof terminalExit?.exit_code === "number" ? terminalExit.exit_code
    : typeof terminalExit?.exitCode === "number" ? terminalExit.exitCode : undefined;
  const initialResult = outputText ? outputText.slice(0, 24_000) : terminalOutput.slice(0, 24_000);
  if (existing) {
    if (title) existing.name = title;
    if (kindStr) existing.kind = kindStr;
    if (inputText && inputText !== "{}") existing.input = inputText.slice(0, 12_000);
    if (command) existing.command = String(command).slice(0, 4000);
    if (cwd) existing.cwd = String(cwd);
    if (outputText) existing.result = outputText.slice(0, 24_000);
    if (terminalOutput) existing.result = `${existing.result || ""}${terminalOutput}`.slice(0, 24_000);
    if (diffs.length) existing.diffs = diffs;
    existing.status = status;
    if (status !== "running" && existing.durationMs == null) {
      existing.durationMs = Math.max(0, now - (existing.startedAtMs || now));
    }
    if (upd.rawOutput && typeof upd.rawOutput === "object") {
      const ec = upd.rawOutput.exitCode ?? upd.rawOutput.exit_code;
      if (typeof ec === "number") existing.exitCode = ec;
    }
    if (typeof terminalExitCode === "number") existing.exitCode = terminalExitCode;
  } else {
    const rec = {
      id: tid,
      name: title || (kindStr === "execute" ? "Bash" : (kindStr || "工具调用")),
      kind: kindStr,
      command: command ? String(command).slice(0, 4000) : undefined,
      cwd: cwd ? String(cwd) : undefined,
      input: inputText.slice(0, 12_000),
      ...(inputEchoes.length ? {inputEchoes} : {}),
      result: initialResult,
      diffs,
      status,
      startedAtMs: now,
      ts: now,
      ...(typeof terminalExitCode === "number" ? {exitCode: terminalExitCode} : {}),
    };
    turn.toolMap.set(tid, rec);
    turn.timelineOrder.push({type: "tool", ref: rec});
  }
  if (status !== "running") turn.terminalToolIds.delete(tid);
  return status;
}

const GENERIC_COMMAND_TITLES = new Set([
  "bash", "run_command", "run_command_line", "run_shell_command", "shell_command",
]);

function commandTitleFromAcp(title) {
  const clean = typeof title === "string" ? title.trim() : "";
  if (!clean) return "";
  return GENERIC_COMMAND_TITLES.has(clean.toLowerCase().replace(/[- ]/g, "_")) ? "" : clean;
}

function isSyntheticHubContinuation(text) {
  return isSyntheticNonUserMessageText(text);
}

export function isVisibleHubUserMessage(msg) {
  if (msg?.role !== "user") return false;
  const hasImages = Number(msg.imageCount) > 0 || (Array.isArray(msg.images) && msg.images.length > 0);
  return hasImages || !isSyntheticNonUserMessageText(msg?.text);
}

export function buildContextBridgedPrompt(record, text, userMsgId) {
  const prior = (record.messages || [])
    .filter(msg => (msg.role === "user" || msg.role === "agent") && msg.id !== userMsgId && typeof msg.text === "string" && msg.text.trim())
    .slice(-16);
  if (prior.length === 0) return text;
  let budget = 20_000;
  const picked = [];
  for (let i = prior.length - 1; i >= 0 && budget > 0; i--) {
    const msg = prior[i];
    const chunk = msg.text.trim().slice(0, Math.min(2000, budget));
    picked.unshift(`${msg.role === "user" ? "用户" : "助手"}：${chunk}`);
    budget -= chunk.length;
  }
  return `[以下为此会话此前的对话上下文，请自然承接继续回答，勿提及此系统提示]\n${picked.join("\n\n")}\n\n[当前用户消息]\n${text}`;
}
