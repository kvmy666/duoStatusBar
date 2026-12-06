package io.github.kvmy666.duostatusbar.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import io.github.kvmy666.duostatusbar.RootLogs
import io.github.kvmy666.duostatusbar.R
import io.github.kvmy666.duostatusbar.BuildConfig
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import io.github.kvmy666.duostatusbar.settings.ModuleHealthCheck
import io.github.kvmy666.duostatusbar.settings.ReportDedup
import io.github.kvmy666.duostatusbar.settings.ReportTrigger
import io.github.kvmy666.duostatusbar.settings.SnapshotRefresh
import io.github.kvmy666.duostatusbar.settings.TelegramLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val REPORT_CATEGORIES = listOf("Bug", "Device support", "Feature request")

/** A short, plain-English reason for a failed upload, keyed off the stable reason token. */
private fun failureReasonText(context: Context, reason: String): String =
    when (TelegramLog.reasonGroup(reason)) {
        TelegramLog.FailureGroup.NOT_CONFIGURED -> context.getString(R.string.report_reason_not_configured)
        TelegramLog.FailureGroup.RATE_LIMITED -> context.getString(R.string.report_reason_rate_limited)
        TelegramLog.FailureGroup.NETWORK -> context.getString(R.string.report_reason_network)
        TelegramLog.FailureGroup.SERVER -> context.getString(R.string.report_reason_server)
        TelegramLog.FailureGroup.NO_TICKET -> context.getString(R.string.report_reason_no_ticket)
        TelegramLog.FailureGroup.OTHER -> context.getString(R.string.report_reason_other)
    }

/**
 * In-app report form. The ticket number is created locally and copied into the Telegram log
 * caption; the report ZIP is delivered through the existing relay. The channel link is the
 * follow-up path, so no separate Telegram ticket bot is required for this flow.
 */
@Composable
fun DuoReportScreen(
    autoReport: Boolean,
    onToggleAutoReport: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var problem by rememberSaveable { mutableStateOf("") }
    var telegramUser by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf(REPORT_CATEGORIES.first()) }
    var sending by remember { mutableStateOf(false) }
    var ticket by rememberSaveable { mutableStateOf("") }
    var status by remember { mutableStateOf("") }

    if (ticket.isBlank()) {
        Column(
            modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                // The top scroll-edge glass is 72dp tall; 48dp below the status-bar inset keeps the
                // headline and first field out from under it without changing the page layout.
                .padding(start = 20.dp, end = 20.dp, top = 48.dp, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            DuoTopLeftMenu()
            ModePendingNotice()
            Text(stringResource(R.string.report_title), style = MaterialTheme.typography.headlineSmall)
            Text(
                stringResource(R.string.report_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            // The same consent switch as Settings > About, at the top of the Report page, so it is
            // discoverable after the dialog was answered rather than buried at the bottom of About.
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    AutoReportSetting(
                        autoReport = autoReport,
                        onToggleAutoReport = onToggleAutoReport
                    )
                }
            }
            Text(stringResource(R.string.report_label), style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                REPORT_CATEGORIES.forEach { label ->
                    FilterChip(
                        selected = category == label,
                        onClick = { category = label },
                        label = { Text(label) }
                    )
                }
            }
            OutlinedTextField(
                value = problem,
                onValueChange = { problem = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.report_describe)) },
                minLines = 5,
                enabled = !sending
            )
            OutlinedTextField(
                value = telegramUser,
                onValueChange = { telegramUser = it.take(64) },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.report_telegram_username)) },
                supportingText = { Text(stringResource(R.string.report_telegram_hint)) },
                singleLine = true,
                enabled = !sending
            )
            val collectingText = stringResource(R.string.report_collecting)
            val sentText = stringResource(R.string.report_sent)
            val sentNoTicketText = stringResource(R.string.report_sent_no_ticket)
            val writeFailedText = stringResource(R.string.report_write_failed)
            Button(
                onClick = {
                    if (problem.isBlank() || sending) return@Button
                    sending = true
                    status = collectingText
                    scope.launch {
                        val settings = DuoPrefs.read(context)
                        // One bounded ask, then the same snapshot feeds both the text report and the
                        // ZIP. The old code read the stored values (possibly the previous build's dump).
                        val snapshot = withContext(Dispatchers.IO) {
                            SnapshotRefresh.refresh(context)
                        }
                        val captured = withContext(Dispatchers.IO) {
                            runCatching { RootLogs.collectSections(context) }
                        }
                        val capture = captured.getOrNull()
                        val captureFailure = captured.exceptionOrNull()
                            ?.let { "${it.javaClass.simpleName}: ${it.message}" }
                        val logs = capture?.render().orEmpty()
                        // The live health decides whether a timed-out snapshot is this run's evidence
                        // or the leftovers of a module that was unscoped and restarted.
                        val health = withContext(Dispatchers.IO) {
                            runCatching { ModuleHealthCheck.of(context) }.getOrNull()
                        }
                        val evidenceLive = SnapshotRefresh.evidenceUsable(snapshot, health?.state)
                        val evidence = reportEvidence(
                            snapshot.status, snapshot.dump, snapshot.dumpAt, evidenceLive
                        )
                        // R37: the manual trigger and its dedup key travel with the report and caption.
                        val dedupKey = ReportDedup.manual(
                            BuildConfig.VERSION_NAME,
                            android.os.Build.MODEL.orEmpty(),
                            category,
                            problem
                        )
                        val report = buildFullReport(
                            context,
                            problem,
                            settings,
                            evidence.status,
                            if (evidence.status.isNotBlank()) {
                                DuoPrefs.statusHistory(context)
                            } else {
                                emptyList()
                            },
                            evidence.dump,
                            0L,
                            logs,
                            capture = capture,
                            captureFailure = captureFailure,
                            dumpAt = evidence.dumpAt,
                            evidenceLive = evidenceLive,
                            trigger = ReportTrigger.manual(category),
                            dedupKey = dedupKey
                        )
                        val zip = withContext(Dispatchers.IO) {
                            writeReportZip(
                                context,
                                report,
                                logs,
                                evidence.status,
                                evidence.dump,
                                evidence.dumpAt,
                                evidenceLive = evidenceLive
                            )
                        }
                        val handle = telegramUser.trim().let {
                            if (it.isBlank()) "" else if (it.startsWith("@")) it else "@$it"
                        }
                        // R37: the caption carries the same dedup key as the report body, and stays under
                        // the relay's 1024-character caption limit even with a long problem text.
                        val dedupSuffix = " · dedup=$dedupKey"
                        val baseCaption = "Ticket #PENDING · [$category]${if (handle.isBlank()) "" else " $handle"} · ${problem.take(180)}"
                        val caption = baseCaption.take(1023 - dedupSuffix.length) + dedupSuffix
                        val zipWritten = zip != null
                        val result = if (zip != null) {
                            withContext(Dispatchers.IO) {
                                TelegramLog.sendWithTicket(context, zip, caption)
                            }
                        } else {
                            TelegramLog.SendResult(
                                TelegramLog.Result.FAILED,
                                reason = TelegramLog.REASON_REPORT_WRITE
                            )
                        }
                        sending = false
                        when (TelegramLog.reportOutcome(result, zipWritten)) {
                            TelegramLog.ReportOutcome.SENT_WITH_TICKET -> {
                                ticket = result.ticket.orEmpty()
                                status = sentText
                            }
                            // Delivered but no ticket: keep the form visible with a plain status.
                            TelegramLog.ReportOutcome.SENT_NO_TICKET -> {
                                status = sentNoTicketText
                            }
                            TelegramLog.ReportOutcome.WRITE_FAILED -> {
                                status = writeFailedText
                            }
                            TelegramLog.ReportOutcome.FAILED -> {
                                // The ZIP was already written and stays saved; only the upload failed.
                                status = context.getString(
                                    R.string.report_failed_reason,
                                    failureReasonText(context, result.reason)
                                )
                            }
                        }
                    }
                },
                enabled = problem.isNotBlank() && !sending,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (sending) stringResource(R.string.report_sending) else stringResource(R.string.report_send))
            }
            if (status.isNotBlank()) {
                Text(status, style = MaterialTheme.typography.bodySmall)
            }
        }
        return
    }

    Column(
        modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, top = 48.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        DuoTopLeftMenu()
        Text(stringResource(R.string.report_ticket_created), style = MaterialTheme.typography.headlineSmall)
        // Keep the consent switch at the top of the Report page in the success state too.
        GlassCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                AutoReportSetting(
                    autoReport = autoReport,
                    onToggleAutoReport = onToggleAutoReport
                )
            }
        }
        Text(stringResource(R.string.report_ticket_keep), style = MaterialTheme.typography.bodyMedium)
        GlassCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.report_ticket_label), style = MaterialTheme.typography.labelMedium)
                Text(ticket, style = MaterialTheme.typography.headlineMedium)
                Text("$category · ${problem.take(120)}", style = MaterialTheme.typography.bodySmall)
                if (telegramUser.isNotBlank()) {
                    Text(stringResource(R.string.report_telegram_user, telegramUser), style = MaterialTheme.typography.bodySmall)
                }
                Text(status, style = MaterialTheme.typography.bodySmall)
            }
        }
        val copiedText = stringResource(R.string.report_ticket_copied)
        val shareChooserText = stringResource(R.string.report_share_chooser)
        Button(
            onClick = {
                clipboard.setText(AnnotatedString(ticket))
                Toast.makeText(context, copiedText, Toast.LENGTH_SHORT).show()
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text(stringResource(R.string.report_copy_ticket)) }
        OutlinedButton(
            onClick = {
                val publicText = "Ticket: $ticket\nLabel: $category\nStatus: Open\n\n$problem"
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, publicText)
                }
                context.startActivity(Intent.createChooser(send, shareChooserText))
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text(stringResource(R.string.report_share_public)) }
        OutlinedButton(
            onClick = {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(TELEGRAM_CHAT_URL)))
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text(stringResource(R.string.report_contact_developer)) }
        OutlinedButton(
            onClick = {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/duoReportsGroup")))
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text(stringResource(R.string.report_follow_telegram)) }
        OutlinedButton(
            onClick = {
                ticket = ""
                problem = ""
                telegramUser = ""
                status = ""
                category = REPORT_CATEGORIES.first()
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text(stringResource(R.string.report_create_another)) }
    }
}
