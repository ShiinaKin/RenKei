package io.sakurasou.renkei.common

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.util.Log
import androidx.core.content.ContextCompat
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import io.sakurasou.renkei.call.IncomingCallReceiptStore
import javax.inject.Inject
import javax.inject.Singleton

interface ContactNameResolver {
    fun resolveDisplayName(phoneNumber: String): String?
}

@Singleton
class AndroidContactNameResolver
@Inject
constructor(
    @ApplicationContext private val context: Context,
) : ContactNameResolver {
    override fun resolveDisplayName(phoneNumber: String): String? {
        val normalized = phoneNumber.trim()
        if (!isContactLookupCandidate(normalized) || !hasReadContactsPermission()) return null

        val lookupUri =
            Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(normalized),
            )
        return runCatching {
            context.contentResolver
                .query(lookupUri, PROJECTION, null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        normalizeContactDisplayName(cursor.getString(0), normalized)
                    } else {
                        null
                    }
                }
        }.onFailure { error ->
            Log.d(TAG, "Contact lookup skipped due to resolver error", error)
        }.getOrNull()
    }

    private fun hasReadContactsPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    private companion object {
        const val TAG = "ContactNameResolver"
        val PROJECTION = arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME)
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class ContactLookupModule {
    @Binds
    @Singleton
    abstract fun bindContactNameResolver(impl: AndroidContactNameResolver): ContactNameResolver
}

internal const val MAX_CONTACT_DISPLAY_NAME_LENGTH = 64

internal fun isContactLookupCandidate(phoneNumber: String): Boolean {
    val trimmed = phoneNumber.trim()
    return trimmed.isNotEmpty() &&
        trimmed != IncomingCallReceiptStore.UNKNOWN_CALLER &&
        trimmed.any(Char::isDigit)
}

internal fun normalizeContactDisplayName(
    rawDisplayName: String?,
    phoneNumber: String,
): String? {
    val number = phoneNumber.trim()
    return rawDisplayName
        ?.trim()
        ?.takeIf { it.isNotBlank() && it != number }
        ?.take(MAX_CONTACT_DISPLAY_NAME_LENGTH)
}

fun formatContactDisplay(
    phoneNumber: String,
    displayName: String?,
): String {
    val number = phoneNumber.trim().ifBlank { IncomingCallReceiptStore.UNKNOWN_CALLER }
    val name = normalizeContactDisplayName(displayName, number)
    return if (name != null) "$name ($number)" else number
}
