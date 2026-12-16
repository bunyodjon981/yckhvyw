package com.example.ui.viewmodel

import com.example.data.model.AdminStats
import com.example.data.model.FirebaseUserRecord
import com.example.data.model.PooledIgAccount

data class AdminUiState(
    val isLoading: Boolean = false,
    val stats: AdminStats = AdminStats(),
    val users: List<FirebaseUserRecord> = emptyList(),
    val userSearchQuery: String = "",
    val pooledAccounts: List<PooledIgAccount> = emptyList(),
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val isSubmittingAction: Boolean = false,
)
