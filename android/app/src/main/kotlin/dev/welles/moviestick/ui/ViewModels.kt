package dev.welles.moviestick.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.welles.moviestick.AppContainer
import dev.welles.moviestick.MovieStickApp

@Composable
fun appContainer(): AppContainer = (LocalContext.current.applicationContext as MovieStickApp).container

@Composable
inline fun <reified T : ViewModel> containerViewModel(crossinline create: (AppContainer) -> T): T {
    val container = appContainer()
    return viewModel(factory = viewModelFactory { initializer { create(container) } })
}
