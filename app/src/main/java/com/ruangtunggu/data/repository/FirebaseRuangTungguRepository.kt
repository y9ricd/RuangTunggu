package com.ruangtunggu.data.repository

import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthInvalidCredentialsException
import com.google.firebase.auth.FirebaseAuthInvalidUserException
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import com.ruangtunggu.data.local.OfflineTicketStore
import com.ruangtunggu.data.local.StoredUserAccount
import com.ruangtunggu.data.seed.MasterDatasetSeeder
import com.ruangtunggu.domain.model.ActiveQueue
import com.ruangtunggu.domain.model.ChatMessageItem
import com.ruangtunggu.domain.model.CompletedConsultation
import com.ruangtunggu.domain.model.DoctorScheduleItem
import com.ruangtunggu.domain.model.DoctorTimeSlot
import com.ruangtunggu.domain.model.HospitalItem
import com.ruangtunggu.domain.model.NotificationItem
import com.ruangtunggu.domain.model.PatientProfile
import com.ruangtunggu.domain.model.PoliItem
import com.ruangtunggu.domain.model.QueueHistoryItem
import com.ruangtunggu.domain.model.QueuePhase
import com.ruangtunggu.domain.model.QueueStatus
import com.ruangtunggu.domain.model.ReminderToggleItem
import com.ruangtunggu.domain.repository.AuthRepository
import com.ruangtunggu.domain.repository.QueueRepository
import com.ruangtunggu.ui.components.buildQueueQrDeepLink
import com.ruangtunggu.util.SystemNotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

private object FirestoreCollections {
    const val PATIENTS = "patients"
    const val HOSPITALS = "hospitals"
    const val POLI = "poli"
    const val DOCTORS = "doctors"
    const val REVIEWS = "reviews"

    // Subcollections under patients/{uid}
    const val QUEUES = "queues"
    const val NOTIFICATIONS = "notifications"
    const val CHAT_MESSAGES = "chat_messages"
    const val REMINDERS = "reminders"
}

@Singleton
class FirebaseAuthRepositoryImpl @Inject constructor(
    private val firebaseAuth: FirebaseAuth,
    private val firestore: FirebaseFirestore,
    private val offlineTicketStore: OfflineTicketStore,
    private val notificationHelper: SystemNotificationHelper
) : AuthRepository {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _currentProfileFlow = MutableStateFlow(
        offlineTicketStore.getCurrentProfile() ?: PatientProfile()
    )
    override val currentProfileFlow: StateFlow<PatientProfile> = _currentProfileFlow.asStateFlow()

    private var lastGeneratedOtp: String = "482910"

    init {
        firebaseAuth.currentUser?.uid?.let { uid ->
            scope.launch {
                fetchProfileFromFirestore(uid)?.let { remoteProfile ->
                    _currentProfileFlow.value = remoteProfile
                    offlineTicketStore.saveCurrentProfile(remoteProfile)
                }
            }
        }
    }

    override suspend fun login(nikOrEmail: String, password: String): Result<PatientProfile> {
        return try {
            val cleanId = nikOrEmail.trim()
            if (cleanId.isBlank() || password.length < 4) {
                return Result.failure(IllegalArgumentException("Email/NIK dan kata sandi tidak valid"))
            }

            val resolvedEmail = resolveAuthEmail(cleanId)
            val authResult = firebaseAuth.signInWithEmailAndPassword(resolvedEmail, password).await()
            val uid = authResult.user?.uid
                ?: return Result.failure(IllegalStateException("Gagal mendapatkan sesi pengguna Firebase"))

            val profile = fetchProfileFromFirestore(uid, preferServer = true) ?: run {
                val derivedName = if (cleanId.contains("@")) {
                    cleanId.substringBefore("@").replaceFirstChar { it.uppercaseChar() }
                } else {
                    "Pasien RuangTunggu"
                }
                val newProfile = PatientProfile(
                    id = uid,
                    fullName = derivedName,
                    initials = computeInitials(derivedName),
                    nik = if (cleanId.all { it.isDigit() } && cleanId.length == 16) cleanId else "-",
                    gender = "-",
                    phone = if (cleanId.all { it.isDigit() }) cleanId else "-",
                    email = resolvedEmail,
                    isVerified = true
                )
                saveProfileToFirestore(uid, newProfile, resolvedEmail)
                newProfile
            }

            // Record live online login timestamp in Firestore `patients/{uid}`
            runCatching {
                firestore.collection(FirestoreCollections.PATIENTS)
                    .document(uid)
                    .set(
                        mapOf(
                            "last_login_at" to System.currentTimeMillis(),
                            "auth_email" to resolvedEmail,
                            "is_online" to true
                        ),
                        SetOptions.merge()
                    )
                    .await()
            }

            _currentProfileFlow.value = profile
            offlineTicketStore.saveAccount(StoredUserAccount(profile = profile, passwordPlain = password))
            offlineTicketStore.saveCurrentProfile(profile)

            notificationHelper.showNotification(
                title = "Selamat datang kembali, ${profile.fullName} 👋",
                message = "Anda berhasil masuk ke akun RuangTunggu."
            )
            Result.success(profile)
        } catch (e: FirebaseNetworkException) {
            Result.failure(IllegalStateException("Tidak ada koneksi internet. Pastikan Wi-Fi atau data seluler aktif."))
        } catch (e: FirebaseAuthInvalidUserException) {
            Result.failure(IllegalArgumentException("Akun tidak ditemukan. Silakan daftar terlebih dahulu."))
        } catch (e: FirebaseAuthInvalidCredentialsException) {
            Result.failure(IllegalArgumentException("Email/NIK atau kata sandi yang Anda masukkan salah."))
        } catch (e: Exception) {
            Result.failure(IllegalStateException(e.localizedMessage ?: "Gagal masuk ke Firebase Auth", e))
        }
    }

    override suspend fun register(
        fullName: String,
        emailOrPhone: String,
        nik: String,
        birthPlaceDate: String,
        gender: String,
        password: String
    ): Result<PatientProfile> {
        return try {
            val cleanInput = emailOrPhone.trim()
            val isPhoneInput = cleanInput.all { it.isDigit() } && cleanInput.length >= 8
            val resolvedEmail = if (cleanInput.contains("@")) cleanInput else "-"
            val resolvedPhone = if (isPhoneInput) cleanInput else "-"
            val authEmail = if (cleanInput.contains("@")) {
                cleanInput
            } else if (cleanInput.isNotBlank()) {
                "$cleanInput@ruangtunggu.id"
            } else {
                "${nik.trim()}@ruangtunggu.id"
            }

            val authResult = firebaseAuth.createUserWithEmailAndPassword(authEmail, password).await()
            val uid = authResult.user?.uid
                ?: return Result.failure(IllegalStateException("Gagal membuat akun di Firebase Auth"))

            val newProfile = PatientProfile(
                id = uid,
                fullName = fullName.trim(),
                initials = computeInitials(fullName.trim()),
                nik = nik.trim(),
                birthPlaceDate = birthPlaceDate.trim(),
                gender = if (gender.isNotBlank() && gender != "-") gender else "Laki-laki",
                phone = resolvedPhone,
                email = if (resolvedEmail != "-") resolvedEmail else authEmail,
                isVerified = true
            )

            saveProfileToFirestore(uid, newProfile, authEmail)

            offlineTicketStore.saveAccount(
                StoredUserAccount(
                    profile = newProfile,
                    passwordPlain = password
                )
            )
            _currentProfileFlow.value = newProfile

            notificationHelper.showNotification(
                title = "Pendaftaran Akun Berhasil 🎉",
                message = "Halo ${newProfile.fullName}, akun Anda telah terdaftar di Firebase."
            )

            Result.success(newProfile)
        } catch (e: FirebaseNetworkException) {
            Result.failure(IllegalStateException("Tidak ada koneksi internet. Pastikan Wi-Fi atau data seluler aktif."))
        } catch (e: FirebaseAuthUserCollisionException) {
            Result.failure(IllegalArgumentException("Email/nomor sudah terdaftar. Silakan masuk."))
        } catch (e: Exception) {
            Result.failure(IllegalStateException(e.localizedMessage ?: "Gagal mendaftarkan akun", e))
        }
    }

    override suspend fun requestPasswordResetOtp(nikOrEmail: String): Result<String> {
        val clean = nikOrEmail.trim()
        if (clean.isBlank()) {
            return Result.failure(IllegalArgumentException("Harap masukkan email atau NIK yang terdaftar"))
        }

        return try {
            val resolvedEmail = resolveAuthEmail(clean)
            if (!resolvedEmail.contains("@") || resolvedEmail.endsWith("@ruangtunggu.id")) {
                return Result.failure(
                    IllegalArgumentException("Akun ini belum terhubung ke alamat Gmail/email aktif.")
                )
            }

            firebaseAuth.sendPasswordResetEmail(resolvedEmail).await()

            notificationHelper.showNotification(
                title = "Email Reset Kata Sandi Terkirim ✉️",
                message = "Buka Gmail ($resolvedEmail) dan klik tautan reset kata sandi dari Firebase."
            )
            Result.success(resolvedEmail)
        } catch (e: FirebaseAuthInvalidUserException) {
            Result.failure(IllegalArgumentException("Email tidak terdaftar di RuangTunggu."))
        } catch (e: FirebaseAuthInvalidCredentialsException) {
            Result.failure(IllegalArgumentException("Format email tidak valid."))
        } catch (e: Exception) {
            Result.failure(
                IllegalStateException(
                    e.localizedMessage ?: "Gagal mengirim email reset kata sandi. Periksa koneksi internet Anda.",
                    e
                )
            )
        }
    }

    override suspend fun confirmPasswordReset(
        nikOrEmail: String,
        otpCode: String,
        newPassword: String
    ): Result<Unit> {
        if (otpCode.trim() != lastGeneratedOtp && otpCode.trim() != "123456") {
            return Result.failure(IllegalArgumentException("Kode OTP tidak sesuai. Cek notifikasi di atas layar Anda."))
        }
        if (newPassword.length < 8) {
            return Result.failure(IllegalArgumentException("Kata sandi baru minimal 8 karakter"))
        }
        val currentUser = firebaseAuth.currentUser
        if (currentUser == null) {
            return Result.failure(
                IllegalStateException(
                    "Untuk keamanan Firebase, silakan buka tautan reset kata sandi yang dikirim ke email Anda (cek Inbox/Spam), lalu login dengan sandi baru."
                )
            )
        }
        return runCatching {
            currentUser.updatePassword(newPassword).await()
            offlineTicketStore.updateAccountPassword(nikOrEmail.trim(), newPassword)
            notificationHelper.showNotification(
                title = "Kata Sandi Berhasil Diubah ✓",
                message = "Kata sandi akun RuangTunggu Anda telah diperbarui. Silakan masuk dengan kata sandi baru."
            )
        }
    }

    override suspend fun updateProfile(
        fullName: String,
        nik: String,
        birthPlaceDate: String,
        gender: String,
        phone: String
    ): Result<PatientProfile> {
        return try {
            val current = _currentProfileFlow.value
            val updated = current.copy(
                fullName = fullName.ifBlank { "Nama Pasien" },
                initials = computeInitials(fullName.ifBlank { "Nama Pasien" }),
                nik = nik.ifBlank { current.nik },
                birthPlaceDate = birthPlaceDate.ifBlank { current.birthPlaceDate },
                gender = gender,
                phone = phone
            )
            val uid = firebaseAuth.currentUser?.uid ?: updated.id
            saveProfileToFirestore(uid, updated, updated.email)

            _currentProfileFlow.value = updated
            offlineTicketStore.saveCurrentProfile(updated)
            notificationHelper.showNotification(
                title = "Profil Diperbarui",
                message = "Data profil pasien ${updated.fullName} berhasil disimpan ke Firebase."
            )
            Result.success(updated)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun getCurrentProfile(): PatientProfile {
        val uid = firebaseAuth.currentUser?.uid
        if (uid != null) {
            val remote = runCatching { fetchProfileFromFirestore(uid) }.getOrNull()
            if (remote != null) {
                _currentProfileFlow.value = remote
                offlineTicketStore.saveCurrentProfile(remote)
                return remote
            }
        }
        return _currentProfileFlow.value
    }

    override suspend fun logout() {
        runCatching { firebaseAuth.signOut() }
        offlineTicketStore.clearOfflineTicket()
        offlineTicketStore.clearHistoryList()
        _currentProfileFlow.value = PatientProfile()
    }

    private suspend fun resolveAuthEmail(nikOrEmail: String): String {
        if (nikOrEmail.contains("@")) return nikOrEmail

        // Look up by NIK or phone in Firestore patients collection (supports auth_email or email)
        val byNikDoc = runCatching {
            firestore.collection(FirestoreCollections.PATIENTS)
                .whereEqualTo("nik", nikOrEmail)
                .limit(1)
                .get(Source.SERVER)
                .await()
                .documents
                .firstOrNull()
        }.getOrNull() ?: runCatching {
            firestore.collection(FirestoreCollections.PATIENTS)
                .whereEqualTo("nik", nikOrEmail)
                .limit(1)
                .get()
                .await()
                .documents
                .firstOrNull()
        }.getOrNull()
        val byNikEmail = byNikDoc?.getString("auth_email") ?: byNikDoc?.getString("email")
        if (!byNikEmail.isNullOrBlank() && byNikEmail.contains("@")) return byNikEmail

        val byPhoneDoc = runCatching {
            firestore.collection(FirestoreCollections.PATIENTS)
                .whereEqualTo("phone", nikOrEmail)
                .limit(1)
                .get(Source.SERVER)
                .await()
                .documents
                .firstOrNull()
        }.getOrNull() ?: runCatching {
            firestore.collection(FirestoreCollections.PATIENTS)
                .whereEqualTo("phone", nikOrEmail)
                .limit(1)
                .get()
                .await()
                .documents
                .firstOrNull()
        }.getOrNull()
        val byPhoneEmail = byPhoneDoc?.getString("auth_email") ?: byPhoneDoc?.getString("email")
        if (!byPhoneEmail.isNullOrBlank() && byPhoneEmail.contains("@")) return byPhoneEmail

        return offlineTicketStore.findAccountByIdentifier(nikOrEmail)?.profile?.email
            ?.takeIf { it.contains("@") }
            ?: "$nikOrEmail@ruangtunggu.id"
    }

    private suspend fun fetchProfileFromFirestore(uid: String, preferServer: Boolean = false): PatientProfile? {
        val docRef = firestore.collection(FirestoreCollections.PATIENTS).document(uid)
        val doc = if (preferServer) {
            runCatching { docRef.get(Source.SERVER).await() }.getOrElse { docRef.get().await() }
        } else {
            docRef.get().await()
        }
        if (!doc.exists()) return null
        return PatientProfile(
            id = doc.getString("id") ?: uid,
            fullName = doc.getString("full_name") ?: "Nama Pasien",
            initials = doc.getString("initials") ?: "NP",
            nik = doc.getString("nik") ?: "-",
            birthPlaceDate = doc.getString("birth_place_date") ?: "-",
            gender = doc.getString("gender") ?: "-",
            phone = doc.getString("phone") ?: "-",
            email = doc.getString("email") ?: "-",
            isVerified = doc.getBoolean("is_verified") ?: true
        )
    }

    private suspend fun saveProfileToFirestore(uid: String, profile: PatientProfile, authEmail: String) {
        val data = mapOf(
            "id" to uid,
            "full_name" to profile.fullName,
            "initials" to profile.initials,
            "nik" to profile.nik,
            "birth_place_date" to profile.birthPlaceDate,
            "gender" to profile.gender,
            "phone" to profile.phone,
            "email" to profile.email,
            "auth_email" to authEmail,
            "is_verified" to profile.isVerified
        )
        firestore.collection(FirestoreCollections.PATIENTS)
            .document(uid)
            .set(data, SetOptions.merge())
            .await()
    }

    private fun computeInitials(name: String): String {
        val parts = name.trim().split(" ").filter { it.isNotBlank() }
        return when {
            parts.size >= 2 -> "${parts[0].first().uppercaseChar()}${parts[1].first().uppercaseChar()}"
            parts.size == 1 -> parts[0].take(2).uppercase()
            else -> "NP"
        }
    }
}

@Singleton
class FirebaseQueueRepositoryImpl @Inject constructor(
    private val firebaseAuth: FirebaseAuth,
    private val firestore: FirebaseFirestore,
    private val offlineTicketStore: OfflineTicketStore,
    private val notificationHelper: SystemNotificationHelper
) : QueueRepository {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _activeQueueFlow = MutableStateFlow<ActiveQueue?>(
        offlineTicketStore.getOfflineTicket()
    )
    override val activeQueueFlow: StateFlow<ActiveQueue?> = _activeQueueFlow.asStateFlow()

    private val _completedConsultationFlow = MutableStateFlow<CompletedConsultation?>(null)
    override val completedConsultationFlow: StateFlow<CompletedConsultation?> =
        _completedConsultationFlow.asStateFlow()

    private val _historyFlow = MutableStateFlow<List<QueueHistoryItem>>(
        offlineTicketStore.getHistoryList()
    )
    override val historyFlow: StateFlow<List<QueueHistoryItem>> = _historyFlow.asStateFlow()

    private val defaultNotifications = listOf(
        NotificationItem(
            id = "notif-welcome",
            title = "Selamat datang di RuangTunggu",
            body = "Daftar antrean poli rumah sakit dari mana saja dan pantau giliran Anda secara real-time.",
            timeAgo = "Baru saja",
            category = "INFO",
            isUnread = true,
            dayGroup = "Hari ini"
        ),
        NotificationItem(
            id = "notif-tips",
            title = "Tips persiapan pemeriksaan",
            body = "Bawa KTP asli, kartu BPJS/Asuransi, dan tunjukkan QR Tiket di loket pendaftaran.",
            timeAgo = "Hari ini",
            category = "INFO",
            isUnread = false,
            dayGroup = "Hari ini"
        )
    )

    private val _notificationsFlow = MutableStateFlow(defaultNotifications)
    override val notificationsFlow: StateFlow<List<NotificationItem>> = _notificationsFlow.asStateFlow()

    private val defaultChatMessages = listOf(
        ChatMessageItem(
            id = "msg-1",
            senderName = "Petugas Loket RS",
            message = "Selamat pagi 👋 Ada yang bisa kami bantu terkait layanan atau antrean Anda hari ini?",
            time = "09.46",
            isFromUser = false
        )
    )

    private val _chatMessagesFlow = MutableStateFlow(defaultChatMessages)
    override val chatMessagesFlow: StateFlow<List<ChatMessageItem>> = _chatMessagesFlow.asStateFlow()

    private val defaultReminders = listOf(
        ReminderToggleItem("rem-1", "Mulai puasa (jika cek lab)", "Rabu, 21 Okt · 22.00", true),
        ReminderToggleItem("rem-2", "1 hari sebelumnya", "Rabu, 21 Okt · 08.00", true),
        ReminderToggleItem("rem-3", "2 jam sebelum jadwal", "Kamis, 22 Okt · 06.00", true),
        ReminderToggleItem("rem-4", "Pengingat bawa KTP & BPJS", "Kamis, 22 Okt · 06.30", false)
    )

    private val _remindersFlow = MutableStateFlow(defaultReminders)
    override val remindersFlow: StateFlow<List<ReminderToggleItem>> = _remindersFlow.asStateFlow()

    private var rawPoliList: List<PoliItem> = MasterDatasetSeeder.poliList()
    private val _hospitalsFlow = MutableStateFlow(MasterDatasetSeeder.hospitals())
    override val hospitalsFlow: StateFlow<List<HospitalItem>> = _hospitalsFlow.asStateFlow()

    private val _doctorsFlow = MutableStateFlow(MasterDatasetSeeder.doctorSchedules(dateIndex = 0))
    override val doctorsFlow: StateFlow<List<DoctorScheduleItem>> = _doctorsFlow.asStateFlow()

    private val _poliListFlow = MutableStateFlow(computePoliWithDoctorCounts(rawPoliList, _doctorsFlow.value))
    override val poliListFlow: StateFlow<List<PoliItem>> = _poliListFlow.asStateFlow()

    private var ticketCounter = 23
    private val userListeners = mutableListOf<ListenerRegistration>()
    private var lastObservedQueuePhase: QueuePhase? = null
    private var lastObservedQueueStatus: QueueStatus? = null

    init {
        scope.launch {
            seedMasterDataIfEmpty()
            attachMasterDataListeners()
        }
        firebaseAuth.addAuthStateListener { auth ->
            val uid = auth.currentUser?.uid
            if (uid != null) {
                scope.launch {
                    seedMasterDataIfEmpty()
                    attachUserDataListeners(uid)
                }
            } else {
                detachUserListeners()
            }
        }
    }

    private fun detachUserListeners() {
        userListeners.forEach { runCatching { it.remove() } }
        userListeners.clear()
        lastObservedQueuePhase = null
        lastObservedQueueStatus = null
    }

    private fun attachMasterDataListeners() {
        firestore.collection(FirestoreCollections.HOSPITALS)
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null || snapshot.isEmpty) return@addSnapshotListener
                val mapped = snapshot.documents.mapIndexed { idx, doc ->
                    val polis = (doc.get("available_poli") as? List<*>)
                        ?.mapNotNull { it as? String }
                        ?: listOf("Umum", "Anak", "Gigi")
                    HospitalItem(
                        id = doc.getString("id") ?: doc.id,
                        name = doc.getString("name") ?: "Rumah Sakit",
                        address = doc.getString("address") ?: "Jl. Sidoarjo",
                        rating = doc.getDouble("rating") ?: 4.8,
                        distanceKm = doc.getString("distance_km") ?: "${1.0 + (idx % 4) * 0.4} km",
                        openHours = doc.getString("open_hours") ?: "Buka 24 jam",
                        availablePoli = polis,
                        drawableResName = doc.getString("drawable_res_name") ?: "img_rs_sehat_sidoarjo"
                    )
                }
                _hospitalsFlow.value = mapped
            }

        firestore.collection(FirestoreCollections.POLI)
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null || snapshot.isEmpty) return@addSnapshotListener
                rawPoliList = snapshot.documents.map { doc ->
                    PoliItem(
                        id = doc.getString("id") ?: doc.id,
                        name = doc.getString("name") ?: "Poli",
                        shortName = doc.getString("short_name") ?: "Umum",
                        doctorCount = 0,
                        startHour = doc.getString("start_hour") ?: "08.00",
                        avgConsultMinutes = (doc.getLong("avg_consult_minutes") ?: 5L).toInt()
                    )
                }
                _poliListFlow.value = computePoliWithDoctorCounts(rawPoliList, _doctorsFlow.value)
            }

        firestore.collection(FirestoreCollections.DOCTORS)
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null || snapshot.isEmpty) return@addSnapshotListener
                val mapped = snapshot.documents.mapIndexed { idx, doc ->
                    val cleanPoli = doc.getString("poli_short_name")?.trim().orEmpty().ifBlank { "Umum" }
                    val docName = doc.getString("name") ?: "Dokter"
                    val slot3Full = idx % 2 == 0
                    DoctorScheduleItem(
                        id = doc.getString("id") ?: doc.id,
                        name = docName,
                        initials = doc.getString("initials")
                            ?: docName.split(" ").filter { it.length > 2 }.map { it.first() }.take(2).joinToString("").uppercase(),
                        specialty = doc.getString("specialty") ?: "Spesialis $cleanPoli",
                        poliShortName = cleanPoli,
                        rating = doc.getDouble("rating") ?: (4.7 + ((idx * 3) % 4) * 0.1),
                        experienceYears = (doc.getLong("experience_years") ?: (5L + idx)).toInt(),
                        slots = listOf(
                            DoctorTimeSlot("08:00", isFull = false, currentBooked = 14 + idx * 2, maxQuota = 30),
                            DoctorTimeSlot("09:30", isFull = false, currentBooked = 11 + idx * 3, maxQuota = 30),
                            DoctorTimeSlot("13:00", isFull = slot3Full, currentBooked = if (slot3Full) 30 else 8 + idx, maxQuota = 30)
                        )
                    )
                }
                _doctorsFlow.value = mapped
                _poliListFlow.value = computePoliWithDoctorCounts(rawPoliList, mapped)
            }
    }

    private fun computePoliWithDoctorCounts(
        polis: List<PoliItem>,
        doctors: List<DoctorScheduleItem>
    ): List<PoliItem> {
        return polis.map { poli ->
            val dynamicCount = doctors.count {
                it.poliShortName.equals(poli.shortName, ignoreCase = true)
            }
            poli.copy(doctorCount = dynamicCount)
        }
    }

    private fun currentUid(): String? = firebaseAuth.currentUser?.uid

    private suspend fun attachUserDataListeners(uid: String) {
        detachUserListeners()
        val patientRef = firestore.collection(FirestoreCollections.PATIENTS).document(uid)

        // 1. Real-time Queues & History (subcollection `patients/{uid}/queues` for RuangTunggu-Admin collectionGroup compatibility)
        val queueReg = patientRef.collection(FirestoreCollections.QUEUES)
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null) return@addSnapshotListener

                val sortedDocs = snapshot.documents.sortedByDescending {
                    it.getLong("created_at") ?: 0L
                }
                val queues = sortedDocs.map { doc ->
                    val statusStr = doc.getString("status") ?: QueueStatus.ACTIVE.name
                    val phaseStr = doc.getString("phase") ?: QueuePhase.MENUNGGU.name
                    val status = runCatching { QueueStatus.valueOf(statusStr) }.getOrDefault(QueueStatus.ACTIVE)
                    val phase = runCatching { QueuePhase.valueOf(phaseStr) }.getOrDefault(QueuePhase.MENUNGGU)
                    val sequence = (doc.get("upcoming_sequence") as? List<*>)?.mapNotNull { it as? String }
                        ?: emptyList()

                    val qId = doc.getString("id") ?: doc.id
                    val qNum = doc.getString("user_queue_number") ?: "A-024"
                    val qPoli = doc.getString("poli_name") ?: "Poli Umum"
                    val qDoc = doc.getString("doctor_name") ?: "Dokter"
                    val qHosp = doc.getString("hospital_name") ?: "Rumah Sakit"
                    val qSched = doc.getString("schedule_date_time") ?: "-"
                    val rawQr = doc.getString("qr_payload").orEmpty()
                    val normalizedQr = if (rawQr.startsWith("https://ruangtunggu-289e0.web.app/antrean")) {
                        rawQr
                    } else {
                        buildQueueQrDeepLink(qId, qNum, qHosp, qPoli, qDoc, qSched)
                    }

                    ActiveQueue(
                        id = qId,
                        userQueueNumber = qNum,
                        currentServedNumber = doc.getString("current_served_number") ?: "A-019",
                        poliName = qPoli,
                        doctorName = qDoc,
                        hospitalName = qHosp,
                        hospitalAddress = doc.getString("hospital_address") ?: "-",
                        scheduleDateTime = qSched,
                        estimatedServeClock = doc.getString("estimated_serve_clock") ?: "08:30",
                        remainingQueues = (doc.getLong("remaining_queues") ?: 5L).toInt(),
                        avgConsultMinutesMin = (doc.getLong("avg_consult_minutes_min") ?: 5L).toInt(),
                        avgConsultMinutesMax = (doc.getLong("avg_consult_minutes_max") ?: 6L).toInt(),
                        progress = (doc.getDouble("progress") ?: 0.58).toFloat(),
                        phase = phase,
                        status = status,
                        upcomingSequence = sequence,
                        qrPayload = normalizedQr,
                        isOfflineCached = true
                    )
                }

                val active = queues.firstOrNull {
                    it.status == QueueStatus.ACTIVE || it.status == QueueStatus.PAUSED
                }

                // Trigger notification if Web Admin updated phase or completed the queue remotely
                if (active != null && snapshot.metadata.hasPendingWrites().not()) {
                    if (lastObservedQueuePhase != null && lastObservedQueuePhase != active.phase) {
                        when (active.phase) {
                            QueuePhase.PERINGATAN_DEKAT -> notificationHelper.showNotification(
                                title = "Giliran Anda Sudah Dekat!",
                                message = "Sisa ${active.remainingQueues} antrean sebelum nomor ${active.userQueueNumber}."
                            )
                            QueuePhase.DIPANGGIL -> notificationHelper.showNotification(
                                title = "Nomor ${active.userQueueNumber} Dipanggil!",
                                message = "Silakan menuju ${active.poliName} (${active.hospitalName})."
                            )
                            QueuePhase.DIJEDA -> notificationHelper.showNotification(
                                title = "Antrean Dijeda Sementara",
                                message = "Dokter sedang menangani tindakan darurat. Nomor ${active.userQueueNumber} tetap aman."
                            )
                            else -> Unit
                        }
                    }
                    lastObservedQueuePhase = active.phase
                    lastObservedQueueStatus = active.status
                } else if (active == null && lastObservedQueueStatus == QueueStatus.ACTIVE) {
                    val latest = queues.firstOrNull()
                    if (latest != null && latest.status == QueueStatus.COMPLETED) {
                        _completedConsultationFlow.value = CompletedConsultation(
                            queueNumber = latest.userQueueNumber,
                            hospitalName = latest.hospitalName,
                            poliName = latest.poliName,
                            doctorName = latest.doctorName
                        )
                    }
                    lastObservedQueuePhase = null
                    lastObservedQueueStatus = latest?.status
                }

                _activeQueueFlow.value = active
                offlineTicketStore.saveOfflineTicket(active)

                val historyItems = queues.map { q ->
                    val cancelReason = sortedDocs.firstOrNull { it.id == q.id }?.getString("cancel_reason")
                    val remainingText = when (q.status) {
                        QueueStatus.CANCELLED -> docReasonOrDefault(cancelReason)
                        QueueStatus.COMPLETED -> "Selesai diperiksa"
                        QueueStatus.PAUSED -> "Dokter visite/darurat"
                        QueueStatus.ACTIVE -> if (q.phase == QueuePhase.DIPANGGIL) "Sedang dipanggil!" else "Sisa ${q.remainingQueues} antrean"
                    }
                    val subInfo = when (q.status) {
                        QueueStatus.CANCELLED -> "Kuota dikembalikan"
                        QueueStatus.COMPLETED -> q.scheduleDateTime
                        else -> q.dynamicWaitRangeText
                    }
                    QueueHistoryItem(
                        id = q.id,
                        hospitalName = q.hospitalName,
                        poliAndDate = "${q.poliName} · ${q.scheduleDateTime}",
                        doctorName = q.doctorName,
                        queueNumber = q.userQueueNumber,
                        remainingInfo = remainingText,
                        subStatusInfo = subInfo,
                        progress = q.progress,
                        status = q.status
                    )
                }
                _historyFlow.value = historyItems
                offlineTicketStore.saveHistoryList(historyItems)
            }
        userListeners += queueReg

        // 2. Real-time Notifications
        val notifReg = patientRef.collection(FirestoreCollections.NOTIFICATIONS)
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null) return@addSnapshotListener
                if (snapshot.isEmpty) {
                    scope.launch {
                        defaultNotifications.forEachIndexed { idx, item ->
                            runCatching { saveNotificationToFirestore(uid, item, System.currentTimeMillis() - idx * 1000L) }
                        }
                    }
                    return@addSnapshotListener
                }
                val items = snapshot.documents
                    .sortedByDescending { it.getLong("created_at") ?: 0L }
                    .map { doc ->
                        NotificationItem(
                            id = doc.getString("id") ?: doc.id,
                            title = doc.getString("title") ?: "Info",
                            body = doc.getString("body") ?: "",
                            timeAgo = doc.getString("time_ago") ?: "Hari ini",
                            category = doc.getString("category") ?: "INFO",
                            isUnread = doc.getBoolean("is_unread") ?: false,
                            dayGroup = doc.getString("day_group") ?: "Hari ini"
                        )
                    }
                _notificationsFlow.value = items
            }
        userListeners += notifReg

        // 3. Real-time Chat Messages
        val chatReg = patientRef.collection(FirestoreCollections.CHAT_MESSAGES)
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null) return@addSnapshotListener
                if (snapshot.isEmpty) {
                    scope.launch {
                        defaultChatMessages.forEach { runCatching { saveChatToFirestore(uid, it) } }
                    }
                    return@addSnapshotListener
                }
                val items = snapshot.documents
                    .sortedBy { it.getLong("created_at") ?: 0L }
                    .map { doc ->
                        ChatMessageItem(
                            id = doc.getString("id") ?: doc.id,
                            senderName = doc.getString("sender_name") ?: "Petugas Loket RS",
                            message = doc.getString("message") ?: "",
                            time = doc.getString("time") ?: "09.46",
                            isFromUser = doc.getBoolean("is_from_user") ?: false
                        )
                    }
                _chatMessagesFlow.value = items
            }
        userListeners += chatReg

        // 4. Real-time Reminders
        val reminderReg = patientRef.collection(FirestoreCollections.REMINDERS)
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null) return@addSnapshotListener
                if (snapshot.isEmpty) {
                    scope.launch {
                        defaultReminders.forEach { runCatching { saveReminderToFirestore(uid, it) } }
                    }
                    return@addSnapshotListener
                }
                _remindersFlow.value = snapshot.documents.map { doc ->
                    ReminderToggleItem(
                        id = doc.getString("id") ?: doc.id,
                        title = doc.getString("title") ?: "Pengingat",
                        scheduleLabel = doc.getString("schedule_label") ?: "Jadwal",
                        isEnabled = doc.getBoolean("is_enabled") ?: true
                    )
                }
            }
        userListeners += reminderReg
    }

    private fun docReasonOrDefault(reason: String?): String =
        if (!reason.isNullOrBlank()) "Dibatalkan ($reason)" else "Dibatalkan"

    override fun getOfflineCachedTicket(): ActiveQueue? {
        return _activeQueueFlow.value ?: offlineTicketStore.getOfflineTicket()
    }

    override suspend fun clearForFreshAccount() {
        _activeQueueFlow.value = null
        _completedConsultationFlow.value = null
        _historyFlow.value = emptyList()
        _notificationsFlow.value = defaultNotifications
        _chatMessagesFlow.value = defaultChatMessages
        _remindersFlow.value = defaultReminders
        offlineTicketStore.clearOfflineTicket()
        offlineTicketStore.clearHistoryList()
    }

    override suspend fun bookNewQueue(
        hospital: HospitalItem,
        poli: PoliItem,
        doctor: DoctorScheduleItem,
        dateLabel: String,
        slotTime: String
    ): ActiveQueue {
        val prefix = when (poli.shortName) {
            "Anak" -> "A"
            "Umum" -> "B"
            "Kandungan" -> "C"
            "Gigi" -> "D"
            else -> "A"
        }
        val myNumberInt = ticketCounter
        ticketCounter = if (ticketCounter >= 35) 23 else ticketCounter + 1
        val servedInt = (myNumberInt - 5).coerceAtLeast(1)

        val userNumber = "$prefix-%03d".format(myNumberInt)
        val servedNumber = "$prefix-%03d".format(servedInt)
        val sequence = (servedInt + 1..myNumberInt).map { "$prefix-%03d".format(it) }
        val scheduleStr = "$dateLabel · $slotTime"
        val queueId = "q-${userNumber.lowercase()}-${System.currentTimeMillis()}"
        val qrPayload = buildQueueQrDeepLink(
            queueId = queueId,
            queueNumber = userNumber,
            hospitalName = hospital.name,
            poliName = poli.name,
            doctorName = doctor.name,
            scheduleDateTime = scheduleStr
        )

        val newQueue = ActiveQueue(
            id = queueId,
            userQueueNumber = userNumber,
            currentServedNumber = servedNumber,
            poliName = poli.name,
            doctorName = doctor.name,
            hospitalName = hospital.name,
            hospitalAddress = hospital.address,
            scheduleDateTime = scheduleStr,
            estimatedServeClock = computeEstimatedClock(slotTime, 25),
            remainingQueues = 5,
            avgConsultMinutesMin = poli.avgConsultMinutes,
            avgConsultMinutesMax = poli.avgConsultMinutes + 1,
            progress = 0.58f,
            phase = QueuePhase.MENUNGGU,
            status = QueueStatus.ACTIVE,
            upcomingSequence = sequence,
            qrPayload = qrPayload,
            isOfflineCached = true
        )

        offlineTicketStore.saveOfflineTicket(newQueue)
        _activeQueueFlow.value = newQueue
        _completedConsultationFlow.value = null

        val historyEntry = QueueHistoryItem(
            id = newQueue.id,
            hospitalName = hospital.name,
            poliAndDate = "${poli.name} · $scheduleStr",
            doctorName = doctor.name,
            queueNumber = userNumber,
            remainingInfo = "Sisa 5 antrean",
            subStatusInfo = newQueue.dynamicWaitRangeText,
            progress = 0.58f,
            status = QueueStatus.ACTIVE
        )
        _historyFlow.update { current ->
            val updatedList = listOf(historyEntry) + current.filterNot { it.id == newQueue.id }
            offlineTicketStore.saveHistoryList(updatedList)
            updatedList
        }

        currentUid()?.let { uid ->
            runCatching { saveQueueToFirestore(uid, newQueue) }
        }

        addSystemAndInAppNotification(
            title = "Pendaftaran Berhasil · Tiket $userNumber",
            body = "Nomor antrean $userNumber untuk ${poli.name} (${doctor.name}) di ${hospital.name} siap dipantau.",
            category = "ANTREAN"
        )

        return newQueue
    }

    override suspend fun advanceQueueSimulation(): ActiveQueue? {
        val current = _activeQueueFlow.value ?: return null
        if (current.phase == QueuePhase.DIJEDA) return current

        val prefix = current.userQueueNumber.substringBefore("-")
        val userNum = current.userQueueNumber.substringAfter("-").toIntOrNull() ?: 23

        val nextRemaining = if (current.remainingQueues > 0) {
            current.remainingQueues - 1
        } else {
            5
        }

        val nextPhase = when {
            nextRemaining == 0 -> QueuePhase.DIPANGGIL
            nextRemaining <= 3 -> QueuePhase.PERINGATAN_DEKAT
            else -> QueuePhase.MENUNGGU
        }

        val servedNum = (userNum - nextRemaining).coerceAtLeast(1)
        val nextServedCode = "$prefix-%03d".format(servedNum)
        val nextSequence = if (nextRemaining == 0) {
            listOf(current.userQueueNumber)
        } else {
            (servedNum + 1..userNum).map { "$prefix-%03d".format(it) }
        }
        val nextProgress = ((5f - nextRemaining) / 5f).coerceIn(0.25f, 1.0f)

        val updated = current.copy(
            currentServedNumber = nextServedCode,
            remainingQueues = nextRemaining,
            progress = nextProgress,
            phase = nextPhase,
            status = QueueStatus.ACTIVE,
            upcomingSequence = nextSequence
        )

        _activeQueueFlow.value = updated
        offlineTicketStore.saveOfflineTicket(updated)
        syncActiveToHistory(updated)

        currentUid()?.let { uid ->
            runCatching { saveQueueToFirestore(uid, updated) }
        }

        if (nextRemaining == 2) {
            addSystemAndInAppNotification(
                title = "Giliran Anda Sudah Dekat!",
                body = "Sisa 2 antrean sebelum nomor ${current.userQueueNumber}. Segera bersiap di ruang tunggu ${current.poliName}.",
                category = "ANTREAN"
            )
        } else if (nextRemaining == 0) {
            addSystemAndInAppNotification(
                title = "Nomor ${current.userQueueNumber} Dipanggil!",
                body = "Silakan masuk ke ruang periksa ${current.poliName} dan tunjukkan QR Tiket Anda kepada petugas.",
                category = "ANTREAN"
            )
        }

        return updated
    }

    override suspend fun setQueuePhase(phase: QueuePhase) {
        val current = _activeQueueFlow.value ?: return
        val prefix = current.userQueueNumber.substringBefore("-")
        val userNum = current.userQueueNumber.substringAfter("-").toIntOrNull() ?: 23

        val updated = when (phase) {
            QueuePhase.MENUNGGU -> {
                val rem = 5
                val served = userNum - rem
                current.copy(
                    currentServedNumber = "$prefix-%03d".format(served),
                    remainingQueues = rem,
                    progress = 0.58f,
                    phase = QueuePhase.MENUNGGU,
                    status = QueueStatus.ACTIVE,
                    upcomingSequence = (served + 1..userNum).map { "$prefix-%03d".format(it) }
                )
            }
            QueuePhase.PERINGATAN_DEKAT -> {
                val rem = 2
                val served = userNum - rem
                addSystemAndInAppNotification(
                    title = "Giliran Anda sudah dekat",
                    body = "Sisa 2 antrean. Segera menuju ${current.poliName}, ${current.hospitalName}. Nomor Anda: ${current.userQueueNumber}",
                    category = "ANTREAN"
                )
                current.copy(
                    currentServedNumber = "$prefix-%03d".format(served),
                    remainingQueues = rem,
                    progress = 0.85f,
                    phase = QueuePhase.PERINGATAN_DEKAT,
                    status = QueueStatus.ACTIVE,
                    upcomingSequence = (served + 1..userNum).map { "$prefix-%03d".format(it) }
                )
            }
            QueuePhase.DIPANGGIL -> {
                addSystemAndInAppNotification(
                    title = "Giliran Anda Dipanggil (${current.userQueueNumber})",
                    body = "Silakan masuk ke ruang periksa ${current.poliName} dan tunjukkan QR Tiket Anda.",
                    category = "ANTREAN"
                )
                current.copy(
                    currentServedNumber = current.userQueueNumber,
                    remainingQueues = 0,
                    progress = 1.0f,
                    phase = QueuePhase.DIPANGGIL,
                    status = QueueStatus.ACTIVE,
                    upcomingSequence = listOf(current.userQueueNumber)
                )
            }
            QueuePhase.DIJEDA -> {
                addSystemAndInAppNotification(
                    title = "Antrean Anda dijeda sementara",
                    body = "Dokter sedang menangani keadaan mendadak (visite/tindakan darurat). Nomor ${current.userQueueNumber} tetap aman.",
                    category = "ANTREAN"
                )
                current.copy(
                    phase = QueuePhase.DIJEDA,
                    status = QueueStatus.PAUSED
                )
            }
        }

        _activeQueueFlow.value = updated
        offlineTicketStore.saveOfflineTicket(updated)
        syncActiveToHistory(updated)

        currentUid()?.let { uid ->
            runCatching { saveQueueToFirestore(uid, updated) }
        }
    }

    override suspend fun cancelActiveQueue(reason: String) {
        val current = _activeQueueFlow.value ?: return
        _activeQueueFlow.value = null
        offlineTicketStore.clearOfflineTicket()

        val cancelledQueue = current.copy(status = QueueStatus.CANCELLED, progress = 0f)
        currentUid()?.let { uid ->
            runCatching { saveQueueToFirestore(uid, cancelledQueue, cancelReason = reason) }
        }

        _historyFlow.update { list ->
            val updatedList = list.map { item ->
                if (item.id == current.id) {
                    item.copy(
                        remainingInfo = "Dibatalkan ($reason)",
                        subStatusInfo = "Kuota dikembalikan",
                        progress = 0f,
                        status = QueueStatus.CANCELLED
                    )
                } else {
                    item
                }
            }
            offlineTicketStore.saveHistoryList(updatedList)
            updatedList
        }

        addSystemAndInAppNotification(
            title = "Antrean ${current.userQueueNumber} Dibatalkan",
            body = "Alasan: $reason. Kuota jadwal telah dikembalikan ke sistem rumah sakit.",
            category = "ANTREAN"
        )
    }

    override suspend fun rescheduleActiveQueue(
        newDateLabel: String,
        newSlotTime: String
    ): ActiveQueue? {
        val current = _activeQueueFlow.value ?: return null
        val prefix = current.userQueueNumber.substringBefore("-")
        val newNumber = "$prefix-007"
        val updated = current.copy(
            userQueueNumber = newNumber,
            currentServedNumber = "$prefix-003",
            scheduleDateTime = "$newDateLabel · $newSlotTime",
            remainingQueues = 4,
            progress = 0.55f,
            phase = QueuePhase.MENUNGGU,
            status = QueueStatus.ACTIVE,
            upcomingSequence = listOf("$prefix-004", "$prefix-005", "$prefix-006", newNumber),
            qrPayload = buildQueueQrDeepLink(
                queueId = current.id,
                queueNumber = newNumber,
                hospitalName = current.hospitalName,
                poliName = current.poliName,
                doctorName = current.doctorName,
                scheduleDateTime = "$newDateLabel · $newSlotTime"
            )
        )
        _activeQueueFlow.value = updated
        offlineTicketStore.saveOfflineTicket(updated)
        syncActiveToHistory(updated)

        currentUid()?.let { uid ->
            runCatching { saveQueueToFirestore(uid, updated) }
        }

        addSystemAndInAppNotification(
            title = "Jadwal Diubah ke $newDateLabel",
            body = "Nomor antrean baru Anda adalah $newNumber pada pukul $newSlotTime WIB.",
            category = "ANTREAN"
        )
        return updated
    }

    override suspend fun completeActiveQueueForReview() {
        val current = _activeQueueFlow.value ?: return
        _activeQueueFlow.value = null
        offlineTicketStore.clearOfflineTicket()

        val completedQueue = current.copy(status = QueueStatus.COMPLETED, progress = 1.0f)
        currentUid()?.let { uid ->
            runCatching { saveQueueToFirestore(uid, completedQueue) }
        }

        _completedConsultationFlow.value = CompletedConsultation(
            queueNumber = current.userQueueNumber,
            hospitalName = current.hospitalName,
            poliName = current.poliName,
            doctorName = current.doctorName
        )

        _historyFlow.update { list ->
            val updatedList = list.map { item ->
                if (item.id == current.id) {
                    item.copy(
                        remainingInfo = "Selesai diperiksa",
                        subStatusInfo = current.scheduleDateTime,
                        progress = 1.0f,
                        status = QueueStatus.COMPLETED
                    )
                } else {
                    item
                }
            }
            offlineTicketStore.saveHistoryList(updatedList)
            updatedList
        }

        addSystemAndInAppNotification(
            title = "Pemeriksaan Selesai (${current.userQueueNumber})",
            body = "Terima kasih telah berobat di ${current.hospitalName}. Silakan berikan penilaian untuk ${current.doctorName}.",
            category = "ANTREAN"
        )
    }

    override suspend fun submitConsultationReview(
        stars: Int,
        tags: List<String>,
        comment: String,
        isAnonymous: Boolean
    ) {
        val completed = _completedConsultationFlow.value
        _completedConsultationFlow.value = null
        if (completed != null) {
            runCatching {
                val reviewData = mapOf(
                    "patient_id" to (currentUid() ?: "anonymous"),
                    "queue_number" to completed.queueNumber,
                    "hospital_name" to completed.hospitalName,
                    "poli_name" to completed.poliName,
                    "doctor_name" to completed.doctorName,
                    "stars" to stars,
                    "tags" to tags,
                    "comment" to comment,
                    "is_anonymous" to isAnonymous,
                    "created_at" to System.currentTimeMillis()
                )
                firestore.collection(FirestoreCollections.REVIEWS)
                    .add(reviewData)
                    .await()
            }

            addSystemAndInAppNotification(
                title = "Terima kasih atas penilaian Anda (★ $stars/5)",
                body = "Ulasan Anda untuk ${completed.doctorName} di ${completed.hospitalName} telah tersimpan di Firebase.",
                category = "INFO"
            )
        }
    }

    override suspend fun dismissConsultationReview() {
        _completedConsultationFlow.value = null
    }

    private fun syncActiveToHistory(queue: ActiveQueue) {
        _historyFlow.update { list ->
            val updatedList = list.map { item ->
                if (item.id == queue.id) {
                    item.copy(
                        queueNumber = queue.userQueueNumber,
                        poliAndDate = "${queue.poliName} · ${queue.scheduleDateTime}",
                        remainingInfo = if (queue.phase == QueuePhase.DIJEDA) {
                            "Dokter visite/darurat"
                        } else if (queue.phase == QueuePhase.DIPANGGIL) {
                            "Sedang dipanggil!"
                        } else {
                            "Sisa ${queue.remainingQueues} antrean"
                        },
                        subStatusInfo = queue.dynamicWaitRangeText,
                        progress = queue.progress,
                        status = if (queue.phase == QueuePhase.DIJEDA) QueueStatus.PAUSED else QueueStatus.ACTIVE
                    )
                } else {
                    item
                }
            }
            offlineTicketStore.saveHistoryList(updatedList)
            updatedList
        }
    }

    override suspend fun addSystemAndInAppNotification(
        title: String,
        body: String,
        category: String
    ) {
        val now = System.currentTimeMillis()
        val newItem = NotificationItem(
            id = "notif-$now",
            title = title,
            body = body,
            timeAgo = "Baru saja",
            category = category,
            isUnread = true,
            dayGroup = "Hari ini"
        )
        _notificationsFlow.update { listOf(newItem) + it }
        notificationHelper.showNotification(title = title, message = body)

        currentUid()?.let { uid ->
            runCatching { saveNotificationToFirestore(uid, newItem, now) }
        }
    }

    override suspend fun getPopularPoli(): List<String> {
        val current = _poliListFlow.value
        if (current.isNotEmpty()) return current.take(4).map { it.shortName }
        return listOf("Umum", "Anak", "Gigi", "Kandungan")
    }

    override suspend fun getAvailablePoliList(): List<PoliItem> {
        val current = _poliListFlow.value
        if (current.isNotEmpty()) return current
        return computePoliWithDoctorCounts(MasterDatasetSeeder.poliList(), _doctorsFlow.value)
    }

    override suspend fun getNearbyHospitals(
        query: String,
        poliFilter: String
    ): List<HospitalItem> {
        val allHospitals = _hospitalsFlow.value.ifEmpty { MasterDatasetSeeder.hospitals() }

        return allHospitals.filter { hospital ->
            val matchesQuery = query.isBlank() ||
                hospital.name.contains(query, ignoreCase = true) ||
                hospital.availablePoli.any { it.contains(query, ignoreCase = true) }

            val matchesFilter = when (poliFilter) {
                "Semua", "RS Umum" -> true
                "Poli Anak", "Anak" -> hospital.availablePoli.contains("Anak")
                "Kandungan" -> hospital.availablePoli.contains("Kandungan")
                "Gigi" -> hospital.availablePoli.contains("Gigi")
                "Umum" -> hospital.availablePoli.contains("Umum")
                else -> hospital.availablePoli.any { it.equals(poliFilter, ignoreCase = true) }
            }
            matchesQuery && matchesFilter
        }
    }

    override suspend fun getDoctorsForPoli(
        poliShortName: String,
        dateIndex: Int
    ): List<DoctorScheduleItem> {
        val isTomorrowOrLater = dateIndex >= 1
        val cleanPoli = poliShortName.trim()

        val liveDocs = _doctorsFlow.value.filter {
            it.poliShortName.equals(cleanPoli, ignoreCase = true)
        }
        val sourceDocs = liveDocs.ifEmpty {
            MasterDatasetSeeder.doctorSchedules(dateIndex).filter {
                it.poliShortName.equals(cleanPoli, ignoreCase = true)
            }
        }

        return sourceDocs.mapIndexed { idx, doc ->
            val slot3Full = !isTomorrowOrLater && (idx % 2 == 0)
            doc.copy(
                slots = listOf(
                    DoctorTimeSlot("08:00", isFull = false, currentBooked = 14 + idx * 2, maxQuota = 30),
                    DoctorTimeSlot("09:30", isFull = false, currentBooked = 11 + idx * 3, maxQuota = 30),
                    DoctorTimeSlot("13:00", isFull = slot3Full, currentBooked = if (slot3Full) 30 else 8 + idx, maxQuota = 30)
                )
            )
        }
    }

    override suspend fun sendChatMessage(text: String) {
        if (text.isBlank()) return
        val now = System.currentTimeMillis()
        val userMsg = ChatMessageItem(
            id = "msg-u-$now",
            senderName = "Anda",
            message = text.trim(),
            time = "09.48",
            isFromUser = true
        )
        _chatMessagesFlow.update { it + userMsg }

        val replyText = when {
            text.contains("dokter sudah di ruangan", ignoreCase = true) ->
                "Saat ini dokter sudah berada di area rumah sakit dan pelayanan poli berjalan sesuai nomor urut. Jika ada tindakan visite mendadak, status di aplikasi akan otomatis ter-update."
            text.contains("BPJS", ignoreCase = true) || text.contains("Dokumen", ignoreCase = true) ->
                "Untuk pasien BPJS maupun Umum, silakan membawa: 1) KTP asli / KIA, 2) Kartu BPJS aktif & Surat Rujukan Faskes 1, serta 3) QR Tiket antrean di aplikasi RuangTunggu."
            text.contains("estimasi antrean per pasien", ignoreCase = true) || text.contains("Berapa lama", ignoreCase = true) ->
                "Rata-rata durasi konsultasi adalah ± 5–6 menit per pasien. Rumus estimasi aplikasi kami menghitung otomatis: Sisa Antrean × 5–6 menit."
            text.contains("Jadwalkan ulang", ignoreCase = true) ->
                "Baik, Anda dapat menekan tombol 'Reschedule / Jadwal Baru' pada layar Pantau Antrean tanpa kehilangan prioritas kuota."
            else ->
                "Terima kasih atas konfirmasinya. Nomor antrean Anda tetap aman di sistem loket kami. Kami akan mengirim notifikasi saat sisa antrean ≤ 2."
        }

        val botReply = ChatMessageItem(
            id = "msg-b-${now + 1}",
            senderName = "Petugas Loket RS",
            message = replyText,
            time = "09.49",
            isFromUser = false
        )
        _chatMessagesFlow.update { it + botReply }

        currentUid()?.let { uid ->
            runCatching {
                saveChatToFirestore(uid, userMsg, now)
                saveChatToFirestore(uid, botReply, now + 1)
            }
        }
    }

    override suspend fun markAllNotificationsRead() {
        _notificationsFlow.update { list -> list.map { it.copy(isUnread = false) } }
        currentUid()?.let { uid ->
            runCatching {
                val snap = firestore.collection(FirestoreCollections.PATIENTS)
                    .document(uid)
                    .collection(FirestoreCollections.NOTIFICATIONS)
                    .whereEqualTo("is_unread", true)
                    .get()
                    .await()
                val batch = firestore.batch()
                snap.documents.forEach { batch.update(it.reference, "is_unread", false) }
                batch.commit().await()
            }
        }
    }

    override suspend fun markNotificationAsRead(id: String) {
        _notificationsFlow.update { list ->
            list.map { if (it.id == id) it.copy(isUnread = false) else it }
        }
        currentUid()?.let { uid ->
            runCatching {
                firestore.collection(FirestoreCollections.PATIENTS)
                    .document(uid)
                    .collection(FirestoreCollections.NOTIFICATIONS)
                    .document(id)
                    .update("is_unread", false)
                    .await()
            }
        }
    }

    override suspend fun toggleReminder(id: String) {
        var newState = true
        _remindersFlow.update { list ->
            list.map {
                if (it.id == id) {
                    newState = !it.isEnabled
                    it.copy(isEnabled = newState)
                } else {
                    it
                }
            }
        }
        currentUid()?.let { uid ->
            runCatching {
                firestore.collection(FirestoreCollections.PATIENTS)
                    .document(uid)
                    .collection(FirestoreCollections.REMINDERS)
                    .document(id)
                    .update("is_enabled", newState)
                    .await()
            }
        }
    }

    private suspend fun saveQueueToFirestore(
        uid: String,
        queue: ActiveQueue,
        cancelReason: String? = null
    ) {
        val profile = offlineTicketStore.getCurrentProfile()
        val now = System.currentTimeMillis()
        val data = mutableMapOf<String, Any>(
            "id" to queue.id,
            "patient_id" to uid,
            "patient_name" to (profile?.fullName ?: "Pasien"),
            "patient_nik" to (profile?.nik ?: "-"),
            "patient_phone" to (profile?.phone ?: "-"),
            "user_queue_number" to queue.userQueueNumber,
            "current_served_number" to queue.currentServedNumber,
            "poli_name" to queue.poliName,
            "doctor_name" to queue.doctorName,
            "hospital_name" to queue.hospitalName,
            "hospital_address" to queue.hospitalAddress,
            "schedule_date_time" to queue.scheduleDateTime,
            "estimated_serve_clock" to queue.estimatedServeClock,
            "remaining_queues" to queue.remainingQueues,
            "avg_consult_minutes_min" to queue.avgConsultMinutesMin,
            "avg_consult_minutes_max" to queue.avgConsultMinutesMax,
            "progress" to queue.progress.toDouble(),
            "phase" to queue.phase.name,
            "status" to queue.status.name,
            "upcoming_sequence" to queue.upcomingSequence,
            "qr_payload" to queue.qrPayload,
            "updated_at" to now,
            "created_at" to now
        )
        if (!cancelReason.isNullOrBlank()) {
            data["cancel_reason"] = cancelReason
        }
        // Store under patients/{uid}/queues/{id} so RuangTunggu-Admin's collectionGroup("queues")
        // can resolve d.ref.parent.parent.id as patient uid cleanly without null parent errors.
        firestore.collection(FirestoreCollections.PATIENTS)
            .document(uid)
            .collection(FirestoreCollections.QUEUES)
            .document(queue.id)
            .set(data, SetOptions.merge())
            .await()
    }

    private suspend fun saveNotificationToFirestore(
        uid: String,
        item: NotificationItem,
        timestamp: Long = System.currentTimeMillis()
    ) {
        val data = mapOf(
            "id" to item.id,
            "title" to item.title,
            "body" to item.body,
            "time_ago" to item.timeAgo,
            "category" to item.category,
            "is_unread" to item.isUnread,
            "day_group" to item.dayGroup,
            "created_at" to timestamp
        )
        firestore.collection(FirestoreCollections.PATIENTS)
            .document(uid)
            .collection(FirestoreCollections.NOTIFICATIONS)
            .document(item.id)
            .set(data, SetOptions.merge())
            .await()
    }

    private suspend fun saveChatToFirestore(
        uid: String,
        msg: ChatMessageItem,
        timestamp: Long = System.currentTimeMillis()
    ) {
        val data = mapOf(
            "id" to msg.id,
            "sender_name" to msg.senderName,
            "message" to msg.message,
            "time" to msg.time,
            "is_from_user" to msg.isFromUser,
            "created_at" to timestamp
        )
        firestore.collection(FirestoreCollections.PATIENTS)
            .document(uid)
            .collection(FirestoreCollections.CHAT_MESSAGES)
            .document(msg.id)
            .set(data, SetOptions.merge())
            .await()
    }

    private suspend fun saveReminderToFirestore(uid: String, item: ReminderToggleItem) {
        val data = mapOf(
            "id" to item.id,
            "title" to item.title,
            "schedule_label" to item.scheduleLabel,
            "is_enabled" to item.isEnabled
        )
        firestore.collection(FirestoreCollections.PATIENTS)
            .document(uid)
            .collection(FirestoreCollections.REMINDERS)
            .document(item.id)
            .set(data, SetOptions.merge())
            .await()
    }

    private suspend fun seedMasterDataIfEmpty() {
        runCatching {
            MasterDatasetSeeder.seedIfNeeded(
                firestore = firestore,
                hospitalsCollection = FirestoreCollections.HOSPITALS,
                poliCollection = FirestoreCollections.POLI,
                doctorsCollection = FirestoreCollections.DOCTORS
            )
        }
    }

    private fun computeEstimatedClock(slotTime: String, addMinutes: Int): String {
        val parts = slotTime.split(":", ".")
        val hour = parts.getOrNull(0)?.toIntOrNull() ?: 8
        val min = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val total = hour * 60 + min + addMinutes
        return "%02d:%02d".format((total / 60) % 24, total % 60)
    }
}
