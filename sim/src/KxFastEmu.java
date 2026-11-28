// Derived from FrEmulator.onClockTick() in nikon-firmware-tools (Java/Emulator,
// https://github.com/simeonpilgrim/nikon-firmware-tools), copyright its authors and contributors,
// distributed under that project's licence. Its disclaimer applies to this file:
// THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR IMPLIED
// WARRANTIES ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DAMAGES
// ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE.
package com.nikonhacker.emu;

import com.nikonhacker.disassembly.StatementContext;
import com.nikonhacker.disassembly.fr.FrCPUState;
import com.nikonhacker.disassembly.fr.FrInstructionSet;
import com.nikonhacker.disassembly.fr.FrStatement;
import com.nikonhacker.emu.interrupt.fr.FrInterruptRequest;
import com.nikonhacker.emu.peripherials.interruptController.fr.FrInterruptController;
import com.nikonhacker.emu.trigger.condition.BreakCondition;

/**
 * K-x harness emulator: FrEmulator.onClockTick() with the harness's per-instruction hook called directly.
 *
 * The stock loop goes through Emulator.processConditions() after every instruction: a synchronized block,
 * a boxed HashMap lookup of the PC and an iterator over the condition list. Here the one harness condition
 * (KxBoot.Watcher) is called directly; any other break conditions still go through processConditions().
 * Everything else is FrEmulator.onClockTick() line for line (fetch, decode, execute, cycle listeners,
 * delay slot, interrupt acceptance). Lives in com.nikonhacker.emu because Emulator.context is package-private.
 * -DfastEmu=false in KxBoot uses the stock FrEmulator instead.
 */
public class KxFastEmu extends FrEmulator {
    final BreakCondition watcher;

    public KxFastEmu(Platform platform, BreakCondition watcher) {
        super(platform);
        this.watcher = watcher;
    }

    /** For KxState: the statement context (delay slot, cycle count of the current instruction). */
    public static StatementContext contextOf(Emulator e) { return e.context; }
    public static void setTotalCycles(Emulator e, long c) { e.totalCycles = c; }

    @Override
    public BreakCondition onClockTick() throws EmulationException {
        final StatementContext context = this.context;
        if (context.cycleIncrement > 1) {
            context.cycleIncrement--;
            return null;
        }
        try {
            final FrStatement st = (FrStatement) statement;
            final FrCPUState cpu = (FrCPUState) platform.cpuState;
            st.reset();
            st.getNextStatement(platform.memory, cpu.pc);
            st.setInstruction(FrInstructionSet.instructionMap[st.data[0]]);
            st.decodeOperands(cpu.pc, platform.memory);
            if (logger != null) logIfRequested(logger);
            st.getInstruction().getSimulationCode().simulate(st, context);

            int cycleListenerNumber = 0;
            while (cycleListenerNumber < cycleCounterListeners.size()) {
                CycleCounterListener cycleCounterListener = cycleCounterListeners.get(cycleListenerNumber);
                if (cycleCounterListener.onCycleCountChange(totalCycles, context.cycleIncrement)) cycleListenerNumber++;
                else cycleCounterListeners.remove(cycleCounterListener);
            }
            totalCycles += context.cycleIncrement;

            if (context.nextPc != null) {
                if (context.delaySlotDone) {
                    cpu.pc = context.nextPc;
                    context.nextPc = null;
                    if (context.nextReturnAddress != null) {
                        cpu.setReg(FrCPUState.RP, context.nextReturnAddress);
                        context.nextReturnAddress = null;
                    }
                } else {
                    context.delaySlotDone = true;
                }
            } else if (platform.interruptController.hasPendingRequests()) {
                FrInterruptRequest interruptRequest = (FrInterruptRequest) platform.interruptController.getNextRequest();
                if (interruptRequest != null && cpu.accepts(interruptRequest)) {
                    if (logger != null) {
                        if (logger.isIncludeInterruptMarks())
                            logger.println(platform.getMasterClock().getFormatedTotalElapsedTimeMs() + " ------------------------- Accepting " + interruptRequest);
                        logger.indent();
                    }
                    platform.interruptController.removeEdgeTriggeredRequest(interruptRequest);
                    ((FrInterruptController) platform.interruptController).processInterrupt(interruptRequest.getInterruptNumber(), cpu.pc, context);
                    cpu.setILM(interruptRequest.getICR(), false);
                }
            }

            if (watcher.matches(cpu, platform.memory)) return watcher;
            if (breakConditionsPresent) {
                BreakCondition breakCondition = processConditions();
                if (breakCondition != null) return breakCondition;
            }
            if (sleepIntervalMs != 0) sleep();
        } catch (Exception e) {
            e.printStackTrace();
            System.err.println(e.getMessage());
            System.err.println(platform.cpuState);
            try {
                statement.formatOperandsAndComment(context, false, outputOptions);
                System.err.println("Offending instruction : " + statement);
            } catch (Exception e1) {
                System.err.println("Cannot disassemble offending instruction :" + statement.getFormattedBinaryStatement());
            }
            System.err.println("(on or before PC=0x" + com.nikonhacker.Format.asHex(platform.cpuState.pc, 8) + ")");
            throw new EmulationException(e);
        }
        return null;
    }
}
