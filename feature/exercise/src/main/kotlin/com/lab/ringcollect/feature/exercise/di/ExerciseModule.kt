package com.lab.ringcollect.feature.exercise.di

import com.lab.ringcollect.feature.exercise.DefaultExerciseRepository
import com.lab.ringcollect.feature.exercise.ExerciseRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class ExerciseModule {
    @Binds abstract fun exerciseRepository(impl: DefaultExerciseRepository): ExerciseRepository
}
