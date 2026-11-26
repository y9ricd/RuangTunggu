package com.ruangtunggu.data.seed

import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.ruangtunggu.domain.model.DoctorScheduleItem
import com.ruangtunggu.domain.model.DoctorTimeSlot
import com.ruangtunggu.domain.model.HospitalItem
import com.ruangtunggu.domain.model.PoliItem
import kotlinx.coroutines.tasks.await
import java.util.Locale

/**
 * Dataset master lengkap untuk RuangTunggu:
 * - 12 Rumah Sakit di wilayah Sidoarjo & Surabaya
 * - 14 Poli Spesialis & Umum
 * - 58 Dokter dengan spesialisasi, pengalaman, rating, dan jadwal slot realistis
 *
 * Menggunakan mekanisme versi (`metadata/master_seed.version = 2`) agar dapat
 * melakukan upsert otomatis ke Firestore tanpa menimpa data kustom di masa depan.
 */
object MasterDatasetSeeder {

    private const val SEED_VERSION = 2L

    suspend fun seedIfNeeded(
        firestore: FirebaseFirestore,
        hospitalsCollection: String,
        poliCollection: String,
        doctorsCollection: String
    ) {
        val metaRef = firestore.collection("metadata").document("master_seed")
        val metaSnap = runCatching { metaRef.get().await() }.getOrNull()
        val currentVersion = metaSnap?.getLong("version") ?: 0L

        val hospitalsEmpty = runCatching {
            firestore.collection(hospitalsCollection).limit(1).get().await().isEmpty
        }.getOrDefault(false)

        if (currentVersion >= SEED_VERSION && !hospitalsEmpty) return

        val operations = mutableListOf<Pair<com.google.firebase.firestore.DocumentReference, Map<String, Any>>>()

        hospitals().forEach { h ->
            val ref = firestore.collection(hospitalsCollection).document(h.id)
            operations += ref to mapOf(
                "id" to h.id,
                "name" to h.name,
                "address" to h.address,
                "rating" to h.rating,
                "distance_km" to h.distanceKm,
                "open_hours" to h.openHours,
                "available_poli" to h.availablePoli,
                "drawable_res_name" to h.drawableResName,
                "bpjs_accepted" to true,
                "facilities" to listOf("IGD 24 Jam", "Laboratorium", "Radiologi", "Farmasi", "Antrean Digital")
            )
        }

        poliList().forEach { p ->
            val ref = firestore.collection(poliCollection).document(p.id)
            operations += ref to mapOf(
                "id" to p.id,
                "name" to p.name,
                "short_name" to p.shortName,
                "start_hour" to p.startHour,
                "avg_consult_minutes" to p.avgConsultMinutes
            )
        }

        doctorSchedules(dateIndex = 0).forEach { d ->
            val ref = firestore.collection(doctorsCollection).document(d.id)
            operations += ref to mapOf(
                "id" to d.id,
                "name" to d.name,
                "initials" to d.initials,
                "specialty" to d.specialty,
                "poli_short_name" to d.poliShortName,
                "rating" to d.rating,
                "experience_years" to d.experienceYears
            )
        }

        // Firestore batch limit is 500 writes; chunk safely at 400
        operations.chunked(400).forEach { chunk ->
            val batch = firestore.batch()
            chunk.forEach { (ref, data) ->
                batch.set(ref, data, SetOptions.merge())
            }
            batch.commit().await()
        }

        metaRef.set(
            mapOf(
                "version" to SEED_VERSION,
                "hospitals_count" to hospitals().size,
                "poli_count" to poliList().size,
                "doctors_count" to doctorSchedules(0).size,
                "updated_at" to System.currentTimeMillis()
            ),
            SetOptions.merge()
        ).await()
    }

    fun hospitals(): List<HospitalItem> = listOf(
        HospitalItem(
            id = "rs-sehat-sidoarjo",
            name = "RS Sehat Sidoarjo",
            address = "Jl. Pahlawan No. 12, Sidokumpul, Sidoarjo",
            rating = 4.9,
            distanceKm = "1,2 km",
            openHours = "Buka 24 jam",
            availablePoli = listOf("Umum", "Anak", "Gigi", "Kandungan", "Mata", "Penyakit Dalam", "Jantung", "Saraf", "Kulit", "THT", "Ortopedi", "Paru", "Bedah", "Jiwa"),
            drawableResName = "img_rs_sehat_sidoarjo"
        ),
        HospitalItem(
            id = "rs-harapan-bunda",
            name = "RS Harapan Bunda",
            address = "Jl. Diponegoro No. 45, Lemahputro, Sidoarjo",
            rating = 4.8,
            distanceKm = "1,5 km",
            openHours = "Buka 24 jam",
            availablePoli = listOf("Umum", "Anak", "Gigi", "Kandungan", "THT", "Kulit", "Jiwa"),
            drawableResName = "img_rs_harapan_bunda"
        ),
        HospitalItem(
            id = "rs-medika",
            name = "RS Medika Utama",
            address = "Jl. Ahmad Yani No. 88, Gedangan, Sidoarjo",
            rating = 4.7,
            distanceKm = "1,8 km",
            openHours = "Buka 24 jam",
            availablePoli = listOf("Umum", "Anak", "Gigi", "Mata", "Penyakit Dalam", "Ortopedi", "Bedah"),
            drawableResName = "img_rs_medika"
        ),
        HospitalItem(
            id = "rsud-notopuro",
            name = "RSUD R.T. Notopuro Sidoarjo",
            address = "Jl. Mojopahit No. 667, Celep, Sidoarjo",
            rating = 4.9,
            distanceKm = "2,4 km",
            openHours = "Buka 24 jam",
            availablePoli = listOf("Umum", "Anak", "Gigi", "Kandungan", "Mata", "Penyakit Dalam", "Jantung", "Saraf", "Kulit", "THT", "Ortopedi", "Paru", "Bedah", "Jiwa"),
            drawableResName = "img_rs_sehat_sidoarjo"
        ),
        HospitalItem(
            id = "rsi-siti-hajar",
            name = "RSI Siti Hajar Sidoarjo",
            address = "Jl. Raden Patah No. 70, Bulusidokare, Sidoarjo",
            rating = 4.8,
            distanceKm = "2,9 km",
            openHours = "Buka 24 jam",
            availablePoli = listOf("Umum", "Anak", "Gigi", "Kandungan", "Penyakit Dalam", "Jantung", "Paru", "Bedah"),
            drawableResName = "img_rs_harapan_bunda"
        ),
        HospitalItem(
            id = "rs-delta-surya",
            name = "RS Delta Surya Sidoarjo",
            address = "Jl. Pahlawan No. 9, Jati, Sidoarjo",
            rating = 4.7,
            distanceKm = "3,1 km",
            openHours = "Buka 24 jam",
            availablePoli = listOf("Umum", "Anak", "Gigi", "Kandungan", "Mata", "THT", "Kulit", "Ortopedi"),
            drawableResName = "img_rs_medika"
        ),
        HospitalItem(
            id = "rs-mitra-keluarga-waru",
            name = "RS Mitra Keluarga Waru",
            address = "Jl. Letjen S. Parman No. 8, Waru, Sidoarjo",
            rating = 4.9,
            distanceKm = "5,4 km",
            openHours = "Buka 24 jam",
            availablePoli = listOf("Umum", "Anak", "Gigi", "Kandungan", "Mata", "Penyakit Dalam", "Jantung", "Saraf", "Ortopedi", "Bedah"),
            drawableResName = "img_rs_sehat_sidoarjo"
        ),
        HospitalItem(
            id = "rs-anwar-medika",
            name = "RS Anwar Medika Balongbendo",
            address = "Jl. Raya By Pass Krian KM 33, Balongbendo, Sidoarjo",
            rating = 4.6,
            distanceKm = "8,2 km",
            openHours = "Buka 24 jam",
            availablePoli = listOf("Umum", "Anak", "Kandungan", "Penyakit Dalam", "Paru", "Bedah", "Ortopedi"),
            drawableResName = "img_rs_harapan_bunda"
        ),
        HospitalItem(
            id = "rs-jasem-sidoarjo",
            name = "RS Jasem Sidoarjo",
            address = "Jl. Samanhudi No. 85, Jasem, Sidoarjo",
            rating = 4.6,
            distanceKm = "2,1 km",
            openHours = "07.00 – 21.00 WIB",
            availablePoli = listOf("Umum", "Anak", "Gigi", "Kulit", "THT"),
            drawableResName = "img_rs_medika"
        ),
        HospitalItem(
            id = "rs-rahman-rahim",
            name = "RS Rahman Rahim Sukodono",
            address = "Jl. Raya Saimbang, Kebonagung, Sukodono, Sidoarjo",
            rating = 4.7,
            distanceKm = "4,8 km",
            openHours = "Buka 24 jam",
            availablePoli = listOf("Umum", "Anak", "Kandungan", "Penyakit Dalam", "Bedah"),
            drawableResName = "img_rs_harapan_bunda"
        ),
        HospitalItem(
            id = "rs-citra-medika",
            name = "RS Citra Medika Tarik",
            address = "Jl. Raya Surabaya-Mojokerto KM 44, Tarik, Sidoarjo",
            rating = 4.7,
            distanceKm = "9,5 km",
            openHours = "Buka 24 jam",
            availablePoli = listOf("Umum", "Anak", "Gigi", "Kandungan", "Penyakit Dalam", "Saraf", "Paru"),
            drawableResName = "img_rs_sehat_sidoarjo"
        ),
        HospitalItem(
            id = "rs-bun-sidoarjo",
            name = "RSIA Bunda Sidoarjo",
            address = "Jl. Raya Taman Pinang Indah No. 18, Sidoarjo",
            rating = 4.9,
            distanceKm = "1,9 km",
            openHours = "Buka 24 jam",
            availablePoli = listOf("Umum", "Anak", "Kandungan", "Gigi", "Kulit", "Jiwa"),
            drawableResName = "img_rs_harapan_bunda"
        )
    )

    fun poliList(): List<PoliItem> = listOf(
        PoliItem("poli-umum", "Poli Umum", "Umum", 6, "07.30", avgConsultMinutes = 5),
        PoliItem("poli-anak", "Poli Anak", "Anak", 6, "08.00", avgConsultMinutes = 6),
        PoliItem("poli-gigi", "Poli Gigi & Mulut", "Gigi", 5, "08.30", avgConsultMinutes = 10),
        PoliItem("poli-kandungan", "Poli Kebidanan & Kandungan", "Kandungan", 5, "08.00", avgConsultMinutes = 8),
        PoliItem("poli-mata", "Poli Mata", "Mata", 4, "09.00", avgConsultMinutes = 6),
        PoliItem("poli-penyakit-dalam", "Poli Penyakit Dalam", "Penyakit Dalam", 5, "08.00", avgConsultMinutes = 8),
        PoliItem("poli-jantung", "Poli Jantung & Pembuluh Darah", "Jantung", 4, "08.30", avgConsultMinutes = 10),
        PoliItem("poli-saraf", "Poli Saraf (Neurologi)", "Saraf", 4, "09.00", avgConsultMinutes = 8),
        PoliItem("poli-kulit", "Poli Kulit & Kelamin", "Kulit", 3, "09.30", avgConsultMinutes = 7),
        PoliItem("poli-tht", "Poli THT-KL", "THT", 3, "08.30", avgConsultMinutes = 6),
        PoliItem("poli-ortopedi", "Poli Ortopedi & Tulang", "Ortopedi", 3, "09.00", avgConsultMinutes = 8),
        PoliItem("poli-paru", "Poli Paru & Pernapasan", "Paru", 3, "08.00", avgConsultMinutes = 7),
        PoliItem("poli-bedah", "Poli Bedah Umum", "Bedah", 4, "08.30", avgConsultMinutes = 8),
        PoliItem("poli-jiwa", "Poli Psikiatri & Kesehatan Jiwa", "Jiwa", 3, "09.00", avgConsultMinutes = 12)
    )

    fun doctorsRawForPoli(cleanPoli: String): List<Triple<String, String, String>> = when {
        cleanPoli.equals("Umum", ignoreCase = true) -> listOf(
            Triple("dr. Budi Santoso", "BS", "Dokter Umum"),
            Triple("dr. Siti Aminah", "SA", "Dokter Umum"),
            Triple("dr. Hendra Wijaya", "HW", "Dokter Umum"),
            Triple("dr. Rina Puspita", "RP", "Dokter Umum"),
            Triple("dr. Fajar Pratama", "FP", "Dokter Umum"),
            Triple("dr. Nabila Azzahra", "NA", "Dokter Umum & Konsultasi Primer")
        )
        cleanPoli.equals("Anak", ignoreCase = true) -> listOf(
            Triple("dr. Abdul Halim, Sp.A", "AH", "Spesialis Anak"),
            Triple("dr. Maya Indah, Sp.A", "MI", "Spesialis Anak & Tumbuh Kembang"),
            Triple("dr. Rahmat Hidayat, Sp.A", "RH", "Spesialis Anak"),
            Triple("dr. Clara Wijaya, Sp.A", "CW", "Spesialis Anak & Neonatologi"),
            Triple("dr. Dimas Anggara, Sp.A", "DA", "Spesialis Anak"),
            Triple("dr. Putri Maharani, Sp.A(K)", "PM", "Konsultan Respirologi Anak")
        )
        cleanPoli.equals("Gigi", ignoreCase = true) -> listOf(
            Triple("drg. Ahmad Fauzi, Sp.KG", "AF", "Spesialis Konservasi Gigi"),
            Triple("drg. Ratna Dewi", "RD", "Dokter Gigi Umum"),
            Triple("drg. Bambang Irawan, Sp.BM", "BI", "Spesialis Bedah Mulut"),
            Triple("drg. Nadia Safitri, Sp.Ort", "NS", "Spesialis Ortodonti"),
            Triple("drg. Hendro Wicaksono", "HW", "Dokter Gigi Umum")
        )
        cleanPoli.equals("Kandungan", ignoreCase = true) -> listOf(
            Triple("dr. Diana Kusuma, Sp.OG", "DK", "Spesialis Obstetri & Ginekologi"),
            Triple("dr. Farhan Malik, Sp.OG", "FM", "Spesialis Kebidanan & Kandungan"),
            Triple("dr. Anita Rahayu, Sp.OG", "AR", "Spesialis Obstetri & Ginekologi"),
            Triple("dr. Wulandari, Sp.OG", "WL", "Spesialis Kandungan & Fetomaternal"),
            Triple("dr. Surya Kencana, Sp.OG", "SK", "Spesialis Obstetri & Ginekologi")
        )
        cleanPoli.equals("Mata", ignoreCase = true) -> listOf(
            Triple("dr. Haryanto, Sp.M", "HY", "Spesialis Mata & Katarak"),
            Triple("dr. Jessica Tan, Sp.M", "JT", "Spesialis Mata & Retina"),
            Triple("dr. Agus Prabowo, Sp.M", "AP", "Spesialis Mata"),
            Triple("dr. Lisa Mariana, Sp.M", "LM", "Spesialis Mata Anak")
        )
        cleanPoli.equals("Penyakit Dalam", ignoreCase = true) || cleanPoli.equals("Dalam", ignoreCase = true) -> listOf(
            Triple("dr. Bambang Sutrisno, Sp.PD", "BS", "Spesialis Penyakit Dalam"),
            Triple("dr. Suryo Wibowo, Sp.PD", "SW", "Spesialis Penyakit Dalam & Endokrin"),
            Triple("dr. Ratna Kartika, Sp.PD", "RK", "Spesialis Penyakit Dalam"),
            Triple("dr. Gunawan, Sp.PD-KGEH", "GN", "Konsultan Gastroenterohepatologi"),
            Triple("dr. Eko Prasetyo, Sp.PD-KGH", "EP", "Konsultan Ginjal & Hipertensi")
        )
        cleanPoli.equals("Jantung", ignoreCase = true) -> listOf(
            Triple("dr. Hartono, Sp.JP(K)", "HT", "Konsultan Jantung & Pembuluh Darah"),
            Triple("dr. Nadia Putri, Sp.JP", "NP", "Spesialis Jantung & Pembuluh Darah"),
            Triple("dr. Danu Wicaksono, Sp.JP", "DW", "Spesialis Kardiologi Intervensi"),
            Triple("dr. Bagus Setiawan, Sp.JP", "BS", "Spesialis Aritmia & Gagal Jantung")
        )
        cleanPoli.equals("Saraf", ignoreCase = true) -> listOf(
            Triple("dr. Lukman Hakim, Sp.N", "LH", "Spesialis Neurologi"),
            Triple("dr. Dewi Lestari, Sp.N", "DL", "Spesialis Neurologi & Stroke"),
            Triple("dr. Andreas Wicaksono, Sp.S", "AW", "Spesialis Saraf"),
            Triple("dr. Kartika Sari, Sp.N(K)", "KS", "Konsultan Neurointervensi")
        )
        cleanPoli.equals("Kulit", ignoreCase = true) -> listOf(
            Triple("dr. Claudia Susanti, Sp.DVE", "CS", "Spesialis Dermatologi & Venereologi"),
            Triple("dr. Kevin Pratama, Sp.DVE", "KP", "Spesialis Kulit & Estetika"),
            Triple("dr. Cindy Monica, Sp.KK", "CM", "Spesialis Kulit & Kelamin")
        )
        cleanPoli.equals("THT", ignoreCase = true) -> listOf(
            Triple("dr. Aris Munandar, Sp.THT-BKL", "AM", "Spesialis Telinga Hidung Tenggorok"),
            Triple("dr. Silvia Anggraini, Sp.THT-BKL", "SA", "Spesialis THT & Alergi"),
            Triple("dr. Hendro Basuki, Sp.THT-BKL", "HB", "Spesialis THT-Bedah Kepala Leher")
        )
        cleanPoli.equals("Ortopedi", ignoreCase = true) -> listOf(
            Triple("dr. Reza Pahlevi, Sp.OT", "RP", "Spesialis Ortopedi & Traumatologi"),
            Triple("dr. Yoga Pratama, Sp.OT(K)", "YP", "Konsultan Bedah Tulang Belakang"),
            Triple("dr. Aditya Nugroho, Sp.OT", "AN", "Spesialis Ortopedi Cedera Olahraga")
        )
        cleanPoli.equals("Paru", ignoreCase = true) -> listOf(
            Triple("dr. Wahyu Hidayat, Sp.P", "WH", "Spesialis Paru & Pernapasan"),
            Triple("dr. Fitria Handayani, Sp.P", "FH", "Spesialis Paru & Asma"),
            Triple("dr. Teguh Santoso, Sp.P(K)", "TS", "Konsultan Paru Intervensi")
        )
        cleanPoli.equals("Bedah", ignoreCase = true) -> listOf(
            Triple("dr. Hendrawan, Sp.B", "HD", "Spesialis Bedah Umum"),
            Triple("dr. Kurniawan, Sp.B-KBD", "KW", "Konsultan Bedah Digestif"),
            Triple("dr. Siska Melati, Sp.B", "SM", "Spesialis Bedah Umum"),
            Triple("dr. Arif Rahman, Sp.B", "AR", "Spesialis Bedah Umum & Laparoskopi")
        )
        cleanPoli.equals("Jiwa", ignoreCase = true) -> listOf(
            Triple("dr. Melisa Gunawan, Sp.KJ", "MG", "Spesialis Kedokteran Jiwa"),
            Triple("dr. Bima Sakti, Sp.KJ", "BS", "Spesialis Psikiatri Dewasa & Remaja"),
            Triple("dr. Larasati, Sp.KJ", "LR", "Spesialis Psikiatri & Konseling")
        )
        else -> listOf(
            Triple("dr. Budi Santoso", "BS", "Spesialis $cleanPoli"),
            Triple("dr. Siti Aminah", "SA", "Spesialis $cleanPoli"),
            Triple("dr. Hendra Wijaya", "HW", "Spesialis $cleanPoli")
        )
    }

    fun doctorSchedules(dateIndex: Int): List<DoctorScheduleItem> {
        val isTomorrowOrLater = dateIndex >= 1
        return poliList().flatMap { poli ->
            doctorsRawForPoli(poli.shortName).mapIndexed { idx, (docName, docInitials, docSpecialty) ->
                val rating = 4.6 + ((idx * 3 + poli.shortName.length) % 5) * 0.1
                val expYears = 4 + ((idx * 2 + poli.shortName.length) % 14)
                val slot3Full = !isTomorrowOrLater && (idx % 2 == 0)
                DoctorScheduleItem(
                    id = "doc-${poli.shortName.lowercase().replace(" ", "-")}-$idx",
                    name = docName,
                    initials = docInitials,
                    specialty = docSpecialty,
                    poliShortName = poli.shortName,
                    rating = String.format(Locale.US, "%.1f", rating.coerceAtMost(5.0)).toDoubleOrNull() ?: 4.8,
                    experienceYears = expYears,
                    slots = listOf(
                        DoctorTimeSlot("08:00", isFull = false, currentBooked = 12 + idx * 2, maxQuota = 30),
                        DoctorTimeSlot("09:30", isFull = false, currentBooked = 10 + idx * 3, maxQuota = 30),
                        DoctorTimeSlot("13:00", isFull = slot3Full, currentBooked = if (slot3Full) 30 else 8 + idx, maxQuota = 30)
                    )
                )
            }
        }
    }
}
