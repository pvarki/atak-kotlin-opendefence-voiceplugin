package fi.opendefence.atak.voice.probe

import java.lang.reflect.Field

object JavaReflectionProbe {
    fun probe(target: Any): Any? = target.javaClass.getDeclaredMethod("run").invoke(target)
}

object DeclaredFieldsProbe {
    fun probe(type: Class<*>): Any = type.declaredFields
}

object AccessibleProbe {
    fun probe(field: Field) {
        field.isAccessible = true
    }
}

object MethodsProbe {
    fun probe(type: Class<*>): Any = type.methods
}

object ConstructorsProbe {
    fun probe(type: Class<*>): Any = type.constructors.first().newInstance()
}
