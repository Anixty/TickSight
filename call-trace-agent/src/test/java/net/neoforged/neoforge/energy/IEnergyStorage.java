package net.neoforged.neoforge.energy;

/** Interface descriptor fixture for the JDK-only bytecode suite. */
public interface IEnergyStorage {
    int receiveEnergy(int amount, boolean simulate);
}
