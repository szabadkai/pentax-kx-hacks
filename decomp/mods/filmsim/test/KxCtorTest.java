import com.nikonhacker.disassembly.CPUState;
import com.nikonhacker.disassembly.OutputOption;
import com.nikonhacker.disassembly.fr.FrCPUState;
import com.nikonhacker.emu.FrEmulator;
import com.nikonhacker.emu.MasterClock;
import com.nikonhacker.emu.Platform;
import com.nikonhacker.emu.trigger.condition.BreakCondition;
import com.nikonhacker.emu.memory.DebuggableMemory;
import com.nikonhacker.emu.memory.Memory;
import com.nikonhacker.emu.peripherials.interruptController.fr.FrInterruptController;
import com.nikonhacker.emu.trigger.BreakTrigger;
import java.io.File;
import java.util.EnumSet;

/** Call the CCrossProcess constructor (0x1054B7B2) on its own and dump the object it builds.
 *  java KxCtorTest MAIN.bin  ->  "R4=..., SP=..., steps=..." then the 0xEC-byte object as hex. */
public class KxCtorTest {
    static final int CTOR = 0x1054B7B2, OBJ = 0xC0F00000, SP = 0xC0F80000, MAGIC = 0x10FFFFF0, SIZE = 0xEC;
    static long steps;

    public static void main(String[] a) throws Exception {
        Platform platform = new Platform(new MasterClock());
        FrCPUState cpu = new FrCPUState(CTOR);
        platform.setCpuState(cpu);
        DebuggableMemory mem = new DebuggableMemory(false);
        mem.loadFile(new File(a[0]), 0x10000000, false);
        platform.setMemory(mem);
        FrInterruptController ic = new FrInterruptController(platform);
        platform.setInterruptController(ic);
        for (int i = 0; i < SIZE + 0x40; i++) mem.store8(OBJ - 0x20 + i, 0xAA, null);   // poison, incl. guard bytes
        for (int i = 0; i < 0x400; i++) mem.store8(SP - 0x200 + i, 0x55, null);
        cpu.setReg(4, OBJ);
        cpu.setReg(15, SP);
        cpu.setReg(14, SP);
        cpu.setReg(FrCPUState.RP, MAGIC);
        FrEmulator emu = new FrEmulator(platform);
        emu.setContext(mem, cpu, ic);
        emu.setOutputOptions(EnumSet.noneOf(OutputOption.class));
        emu.clearBreakConditions();
        emu.addBreakCondition(new BreakCondition() {
            public BreakTrigger getBreakTrigger() { return null; }
            public boolean matches(CPUState s, Memory m) {
                steps++;
                if (cpu.pc == MAGIC) return true;
                if (cpu.pc < 0x10000000 || cpu.pc >= 0x10A00000) throw new RuntimeException(String.format("pc left ROM: %08X", cpu.pc));
                return steps > 100000;
            }
        });
        emu.play();
        System.out.printf("pc=%08X R4=%08X SP=%08X steps=%d%n", cpu.pc, cpu.getReg(4), cpu.getReg(15), steps);
        StringBuilder sb = new StringBuilder();
        for (int i = -0x20; i < SIZE + 0x20; i++) sb.append(String.format("%02X", mem.loadUnsigned8(OBJ + i, null)));
        System.out.println("OBJ " + sb);
    }
}
