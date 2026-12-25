package com.galiais.agent.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshots.SnapshotStateList
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.CHAT_DRAFT_MAX_CHARS
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.DraftAttachments
import com.galiais.agent.engine.DraftAttachmentSnapshot
import com.galiais.agent.engine.ImageAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class ChatDraftAttachments(
    private val app: GaliaisApplication,
    private val key: ConversationKey,
    private val composer: ChatDraftSession,
    private val attachments: SnapshotStateList<ImageAttachment>,
    private val draftUi: ChatDraftUiState,
) {
    private val draftAttachmentStore = app.conversations.composerDrafts
    private val draftPersistenceMutex = Mutex()

    @Composable
    fun Observe(keepUnsentDrafts: Boolean) {
        val draftRevision = draftUi.draftAttachmentSnapshot?.revision
        androidx.compose.runtime.DisposableEffect(key.route) {
            draftUi.attachmentScreenActive = true
            onDispose { draftUi.attachmentScreenActive = false }
        }

        LaunchedEffect(key.route, keepUnsentDrafts) {
            draftPersistenceMutex.withLock {
                val cached = draftAttachmentStore.peekCached(key.route, app.settings.state.value.keepUnsentDrafts)
                if (cached != null) {
                    if (draftUi.draftAttachmentSnapshot == null) applyAttachmentSnapshot(cached)
                    draftUi.draftAttachmentsLoaded = true
                } else {
                    val saved = withContext(Dispatchers.IO) {
                        draftAttachmentStore.setPersistenceEnabled(key.route, app.settings.state.value.keepUnsentDrafts)
                    }
                    applyAttachmentSnapshot(saved)
                    draftUi.draftAttachmentsLoaded = true
                }
            }
            draftAttachmentStore.revisions(key.route).collect { revision ->
                draftPersistenceMutex.withLock {
                    if (!draftUi.attachmentRouteMigrated && revision > (draftUi.draftAttachmentSnapshot?.revision ?: -1L)) {
                        val saved = withContext(Dispatchers.IO) { draftAttachmentStore.snapshot(key.route) }
                        applyAttachmentSnapshot(saved)
                    }
                }
            }
        }
        LaunchedEffect(key.route, draftUi.draftAttachmentsLoaded, attachments.toList(), composer.documents.toList(), composer.stashedImages, composer.stashedDocuments, draftRevision) {
            if (!draftUi.draftAttachmentsLoaded) return@LaunchedEffect
            try { persistDraftAttachments() }
            catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { app.conversations.notify("保存附件草稿失败：${error.message ?: "请重试"}") }
        }
    }

    fun send(sent: ChatSubmission, operationId: String, steerTurnId: String?): kotlinx.coroutines.Job {
        val baseline = editableAttachments()
        return app.conversations.sendComposer(key, operationId, sent.text, sent.images, sent.documents, steerTurnId) { saved ->
            if (saved != null) applyAttachmentSnapshot(saved, baseline)
            if (draftUi.attachmentScreenActive) composer.consumeSubmission(sent)
            if (app.settings.conversationDraft(key.route) == sent.draft.text.take(CHAT_DRAFT_MAX_CHARS)) {
                app.settings.setConversationDraft(key.route, "")
            }
        }
    }

    fun enqueue(sent: ChatSubmission) {
        composer.consumeSubmission(sent)
        if (sent.documents.isNotEmpty()) composer.documents.clear()
        if (sent.images.isNotEmpty()) attachments.clear()
        app.settings.setConversationDraft(key.route, "")
        app.conversations.enqueue(key, sent.text, sent.images, documents = sent.documents)
    }

    private fun editableAttachments() = if (composer.editingMessageId != null) {
        DraftAttachments.of(composer.stashedImages, composer.stashedDocuments)
    } else DraftAttachments.of(attachments.toList(), composer.documents.toList())

    fun applyAttachmentSnapshot(saved: DraftAttachmentSnapshot, baseline: DraftAttachments = draftUi.draftAttachmentSnapshot?.attachments ?: DraftAttachments()) {
        if (!draftUi.attachmentScreenActive || draftUi.attachmentRouteMigrated) return
        // Preserve picker/removal changes made while IO was suspended, including during hydration.
        val local = editableAttachments()
        val images = mergeDraftAttachmentImages(
            localImages = local.images,
            savedImages = saved.attachments.images,
            baselineImages = baseline.images,
        )
        val docs = mergeDraftAttachmentDocuments(local.documents, saved.attachments.documents, baseline.documents)
        if (composer.editingMessageId != null) {
            composer.stashedImages = images
            composer.stashedDocuments = docs
        } else {
            attachments.clear()
            attachments.addAll(images)
            composer.documents.clear()
            composer.documents.addAll(docs)
        }
        draftUi.draftAttachmentSnapshot = saved
    }

    suspend fun persistDraftAttachments() = withContext(NonCancellable) {
        draftPersistenceMutex.withLock {
            while (draftUi.draftAttachmentsLoaded && draftUi.attachmentScreenActive && !draftUi.attachmentRouteMigrated) {
                val baseline = draftUi.draftAttachmentSnapshot ?: return@withLock
                val local = editableAttachments()
                if (local == baseline.attachments) return@withLock
                val saved = withContext(Dispatchers.IO) {
                    draftAttachmentStore.setPersistenceEnabled(key.route, app.settings.state.value.keepUnsentDrafts)
                    draftAttachmentStore.saveFiles(key.route, local.images, local.documents, expectedRevision = baseline.revision)
                }
                applyAttachmentSnapshot(saved, if (saved.attachments == local) local else baseline.attachments)
                if (saved.revision == baseline.revision && saved.attachments != local) return@withLock
            }
        }
    }

    suspend fun migrateDraftAttachments(replacementKey: ConversationKey) = withContext(NonCancellable) {
        if (replacementKey == key) return@withContext
        persistDraftAttachments()
        draftPersistenceMutex.withLock {
            withContext(NonCancellable + Dispatchers.IO) {
                draftAttachmentStore.setPersistenceEnabled(replacementKey.route, app.settings.state.value.keepUnsentDrafts)
                draftAttachmentStore.migrateRoute(key.route, replacementKey.route)
            }
            draftUi.attachmentRouteMigrated = true
        }
    }
}
