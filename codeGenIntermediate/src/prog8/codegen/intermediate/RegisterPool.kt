package prog8.codegen.intermediate

import prog8.code.core.AssemblyError
import prog8.intermediate.IRDataType
import prog8.intermediate.RegisterNum

internal class RegisterPool {
    // 99000 - 99399 are reserved for special purposes, the pool skips them:
    // 99000 - 99099 : WORD registers for syscall arguments and response value(s)
    // 99100 - 99199 : BYTE registers for syscall arguments and response value(s)
    // 99200 - 99299 : LONG registers for syscall arguments and response value(s)
    // 99300 - 99399 : QUAD registers for syscall arguments and response value(s)

    private var nextRegister: Int=1
    private val registerTypes: MutableMap<RegisterNum, IRDataType> = mutableMapOf()

    fun getTypes(): Map<RegisterNum, IRDataType> = registerTypes
    fun resetTypes(types: Map<RegisterNum, IRDataType>) {
        // called after register packing
        registerTypes.clear()
        registerTypes.putAll(types)
    }

    init {
        for(i in 99000..99099)
            registerTypes[RegisterNum(i)] = IRDataType.WORD
        for(i in 99100..99199)
            registerTypes[RegisterNum(i)] = IRDataType.BYTE
        for(i in 99200..99299)
            registerTypes[RegisterNum(i)] = IRDataType.LONG
        for(i in 99300..99399)
            registerTypes[RegisterNum(i)] = IRDataType.QUAD
    }

    fun next(type: IRDataType): Int {
        nextRegister = RegisterNum.skipReserved(nextRegister)
        if(nextRegister>RegisterNum.MAX)
            throw AssemblyError("register pool depleted")
        val result = nextRegister
        nextRegister++
        registerTypes[RegisterNum(result)] = type
        return result
    }
}
